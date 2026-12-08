package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.MainChatModelPolicy
import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderRawConfig
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.backend.ProviderRawConfigDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.util.Locale

/**
 * Local, non-secret model binding for automation. A confirmed profile is reusable; a shared definition version
 * additionally needs a device allowance recorded here. Validation reuses the production provider decoder and model
 * policy and never opens a connection.
 */
internal class MainAutomationModels(
    private val file: File,
    private val config: ProviderConfigService,
    private val policy: MainChatModelPolicy,
) {
    private val mutex = Mutex()

    /** The reopenable profile, revalidated with the same strict decoder; damaged bytes read as absent. */
    suspend fun current(): AutomationModelDraft? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val stored = read() ?: return@withContext null
            val candidate = normalized(stored.profile)
            runCatching { validate(candidate) }.getOrNull() ?: return@withContext null
            candidate
        }
    }

    suspend fun saveConfirmed(draft: AutomationModelDraft): Unit = mutex.withLock {
        withContext(Dispatchers.IO) {
            val candidate = normalized(draft)
            validate(candidate)
            val existing = read()
            val keepGrants = existing != null && normalized(existing.profile) == candidate
            write(Stored(candidate, if (keepGrants) existing.drafts else emptyMap()))
        }
    }

    suspend fun clear() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val target = file.absoluteFile.toPath()
            Files.deleteIfExists(target)
            target.parent?.let { directory ->
                if (!Files.isDirectory(directory)) return@let
                Files.newDirectoryStream(directory).use { stream ->
                    stream.filter {
                        it.fileName.toString().let { name -> name.startsWith(SCRATCH_PREFIX) && name.endsWith(SCRATCH_SUFFIX) }
                    }
                        .forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    /**
     * Records the device allowance for exactly this definition version, and only while the stored profile
     * still passes the strict decoder and still answers [requestedModelId] (its model id or profile id).
     *
     * A missing, damaged or mismatched binding writes nothing and answers `false`; the older two-argument
     * call keeps its throw-free, value-free behavior for existing callers.
     */
    suspend fun authorizeDefinition(id: String, version: Long, requestedModelId: String? = null): Boolean {
        require(id.isNotEmpty() && id.length <= 128) { "invalid definition id" }
        require(version > 0) { "invalid definition version" }
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val stored = read() ?: return@withContext false
                val profile = normalized(stored.profile)
                // A damaged binding must not accumulate allowances; only a valid profile gets grants.
                runCatching { validate(profile) }.getOrNull() ?: return@withContext false
                if (!matchesRequested(profile, requestedModelId)) return@withContext false
                val grants = LinkedHashMap(stored.drafts)
                grants[id] = version
                while (grants.size > MAX_GRANTS) grants.remove(grants.keys.first())
                write(stored.copy(drafts = grants))
                true
            }
        }
    }

    /** The caller may name the candidate by model id or profile id; anything else is another profile. */
    private fun matchesRequested(profile: AutomationModelDraft, requestedModelId: String?): Boolean =
        requestedModelId == null || requestedModelId == profile.modelId || requestedModelId == profile.profileId

    suspend fun modelForGraph(): ChatGenerationModel? = model { stored, _ -> AutomationModelRoute.model(stored.profile) }

    suspend fun modelForDefinition(id: String, version: Long, requestedModelId: String?): ChatGenerationModel? {
        if (id.isEmpty() || id.length > 128 || version <= 0) return null
        return model { stored, _ ->
            if (stored.drafts[id] != version) return@model null
            // The caller may name this candidate by its model id or its profile id; never another profile.
            if (requestedModelId != null &&
                requestedModelId != stored.profile.modelId &&
                requestedModelId != stored.profile.profileId
            ) {
                return@model null
            }
            AutomationModelRoute.model(stored.profile)
        }
    }

    /**
     * Reopened bytes are untrusted: the reopened profile must still pass the same strict validation before any model is
     * built. Re-validation never rewrites the file, so a damaged binding fails closed until it is saved again or cleared.
     */
    private suspend fun model(require: (Stored, File) -> ChatGenerationModel?): ChatGenerationModel? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val stored = read() ?: return@withContext null
            runCatching { validate(normalized(stored.profile)) }.getOrNull() ?: return@withContext null
            require(stored, file)
        }
    }

    private fun validate(draft: AutomationModelDraft) {
        require(draft.profileId.isNotEmpty() && draft.profileId.length <= 128) { "invalid profile id" }
        require(draft.modelId.isNotBlank() && draft.modelId.length <= 512) { "invalid model id" }
        require(draft.window in ChatModelConfirmationWindow) { "window not supported" }
        require(ProviderProtocol.fromWire(draft.protocol) != null) { "invalid protocol" }
        require(AuthMode.fromWire(draft.authMode) != null) { "invalid auth mode" }
        require(draft.inputLimit == null || draft.inputLimit in 1..draft.window) { "invalid input limit" }
        require((draft.credentialReference == null) == (draft.authMode == AuthMode.NONE.wireName)) {
            "credential reference does not match auth mode"
        }
        draft.credentialReference?.let {
            require(it.matches(CREDENTIAL_REFERENCE)) { "credential must be an opaque reference" }
        }
        validateRoute(draft, decode(draft))
    }

    private fun decode(draft: AutomationModelDraft): ProviderSelection =
        when (val selection = ProviderRawConfigDecoder.decodeSelection(ProviderRawConfig(AutomationModelRoute.route(draft).literal()))) {
            is ProviderResult.Success -> selection.value
            is ProviderResult.Failure -> throw IllegalArgumentException("provider selection rejected: ${selection.failure.code}")
            ProviderResult.Cancelled -> throw IllegalStateException("provider selection cancelled")
        }

    /** Confirms exactly the endpoint/model/auth combination the provider route accepts; never opens a connection. */
    private fun validateRoute(draft: AutomationModelDraft, decoded: ProviderSelection) {
        require(decoded.profile.id == draft.profileId && decoded.profile.model == draft.modelId) { "model mismatch" }
        when (val resolved = config.resolve(decoded)) {
            is ProviderResult.Success -> Unit
            is ProviderResult.Failure -> throw IllegalArgumentException("provider route rejected: ${resolved.failure.code}")
            ProviderResult.Cancelled -> throw IllegalStateException("provider resolution cancelled")
        }
        require(decoded.vendor.baseUrl.trimEnd('/') == draft.endpoint) { "endpoint mismatch" }
        require(decoded.vendor.connection.authMode == AuthMode.fromWire(draft.authMode)) { "auth mismatch" }
        require(decoded.vendor.credential?.key == draft.credentialReference) { "credential mismatch" }
        val confirmation = AutomationModelRoute.confirmation(draft)
        require(confirmation.appliesTo(decoded.vendor.baseUrl, decoded.profile.model)) { "confirmation mismatch" }
        val resolved = policy.resolve(decoded, confirmation, null)
        require(resolved is ProviderResult.Success) { "model is not confirmed for this provider" }
    }

    private fun normalized(draft: AutomationModelDraft): AutomationModelDraft = draft.copy(
        endpoint = draft.endpoint.trim().trimEnd('/'),
        modelId = draft.modelId.trim(),
        auth = draft.auth.copy(
            protocol = draft.protocol.trim().lowercase(Locale.ROOT),
            authMode = draft.authMode.trim().lowercase(Locale.ROOT),
        ),
    )

    private fun read(): Stored? {
        val target = file.absoluteFile
        val path = target.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        if (target.length() !in 1..MAX_BYTES) return null
        val text = try {
            target.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            return null
        }
        return try {
            decode(JsonValue.parseObject(text))
        } catch (_: Exception) {
            null
        }
    }

    private fun decode(root: JsonValue.Object): Stored {
        require(root.keys().toSet() == setOf("version", "profile", "drafts")) { "unexpected fields" }
        require(JsonFields.integer(root, "version") == FORMAT_VERSION) { "unsupported format" }
        val profile = strictDraft(JsonFields.objectValue(root, "profile"))
        val drafts = LinkedHashMap<String, Long>()
        JsonFields.objectValue(root, "drafts").keys().forEach { key ->
            require(key.isNotEmpty() && key.length <= 128) { "invalid definition id" }
            val version = JsonFields.integer(JsonFields.objectValue(root, "drafts"), key)
            require(version > 0) { "invalid definition version" }
            drafts[key] = version
        }
        return Stored(profile, drafts)
    }

    private fun strictDraft(value: JsonValue.Object): AutomationModelDraft {
        require(
            value.keys().toSet() ==
                setOf(
                    "profileId", "providerType", "endpoint", "modelId", "protocol", "authMode",
                    "credentialReference", "window", "inputLimit",
                ),
        ) { "unexpected profile fields" }
        return AutomationModelDraft(
            profileId = JsonFields.string(value, "profileId"),
            endpoint = JsonFields.string(value, "endpoint"),
            modelId = JsonFields.string(value, "modelId"),
            window = checkedInt(JsonFields.integer(value, "window")),
            auth = AutomationModelAuth(
                providerType = JsonFields.string(value, "providerType"),
                protocol = JsonFields.string(value, "protocol"),
                authMode = JsonFields.string(value, "authMode"),
                credentialReference = JsonFields.optionalString(value, "credentialReference"),
            ),
            inputLimit = JsonFields.optionalInteger(value, "inputLimit")?.let(::checkedInt),
        )
    }

    private fun write(stored: Stored) {
        val directory = file.absoluteFile.parentFile ?: throw IllegalArgumentException("model binding has no directory")
        ensureDirectory(directory)
        val target = file.absoluteFile.toPath()
        require(!Files.isSymbolicLink(target)) { "refusing symbolic link target" }
        val bytes = encode(stored).toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..MAX_BYTES) { "model binding exceeds limit" }
        val temp = Files.createTempFile(directory.toPath(), SCRATCH_PREFIX, SCRATCH_SUFFIX)
        try {
            FileOutputStream(temp.toFile()).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            sync(directory)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun ensureDirectory(directory: File) {
        if (Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return
        require(!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) { "model binding directory is not a directory" }
        Files.createDirectories(directory.toPath())
    }

    private fun sync(directory: File) {
        FileChannel.open(directory.toPath(), READ, NOFOLLOW_LINKS).use { it.force(true) }
    }

    private fun encode(stored: Stored): String {
        val profile = stored.profile
        return JsonValue.Object.Builder()
            .put("version", JsonValue.integer(FORMAT_VERSION))
            .put(
                "profile",
                JsonValue.Object.Builder()
                    .put("profileId", profile.profileId)
                    .put("providerType", profile.providerType)
                    .put("endpoint", profile.endpoint)
                    .put("modelId", profile.modelId)
                    .put("protocol", profile.protocol)
                    .put("authMode", profile.authMode)
                    .put("credentialReference", profile.credentialReference?.let { JsonValue.Text(it) } ?: JsonValue.Null)
                    .put("window", profile.window)
                    .put("inputLimit", profile.inputLimit?.let { JsonValue.integer(it.toLong()) } ?: JsonValue.Null)
                    .build(),
            )
            .put("drafts", JsonValue.Object.from(stored.drafts.mapValues { JsonValue.integer(it.value) }))
            .build()
            .canonical() + "\n"
    }

    private fun checkedInt(value: Long): Int {
        require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "integer out of range" }
        return value.toInt()
    }

    private data class Stored(val profile: AutomationModelDraft, val drafts: Map<String, Long>)

    private companion object {
        val ChatModelConfirmationWindow = 8_192..2_000_000
        const val FORMAT_VERSION = 1L
        const val MAX_BYTES = 256 * 1024
        const val MAX_GRANTS = 64
        const val SCRATCH_PREFIX = "model-"
        const val SCRATCH_SUFFIX = ".tmp"
        val CREDENTIAL_REFERENCE = Regex("provider\\.chat\\.[A-Za-z0-9._-]{1,64}")
    }
}
