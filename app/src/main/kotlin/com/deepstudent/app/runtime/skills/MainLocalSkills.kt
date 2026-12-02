package com.deepstudent.app.runtime.skills

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.skills.api.SkillBody
import com.deepstudent.features.skills.api.SkillDependencyInventory
import com.deepstudent.features.skills.api.SkillDependencyPartners
import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageKey
import com.deepstudent.features.skills.api.SkillPackageListing
import com.deepstudent.features.skills.api.SkillPackageMetadata
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_SESSION
import com.deepstudent.features.skills.api.SkillPackageProblem.INVENTORY_UNAVAILABLE
import com.deepstudent.features.skills.api.SkillPackageProblem.NOT_TRUSTED
import com.deepstudent.features.skills.api.SkillPackageProblem.STALE_SELECTION
import com.deepstudent.features.skills.api.SkillPackageProblem.UNSATISFIED_REQUIREMENTS
import com.deepstudent.features.skills.api.SkillTrust
import com.deepstudent.features.skills.backend.SkillPackageService
import com.deepstudent.features.skills.data.FileSkillTrustStore
import com.deepstudent.features.skills.data.ZipSkillPackageSource
import com.deepstudent.platform.backupzip.CheckedZipArchive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import kotlin.coroutines.cancellation.CancellationException

internal class MainLocalSkills(
    installationRoot: File,
    trustRoot: File,
    private val readInventory: suspend () -> SkillDependencyInventory,
    private val partners: SkillDependencyPartners,
    private val logger: Logger,
) {
    private val files = MainSkillPackageFiles(installationRoot, trustRoot)
    private val mutex = Mutex()
    private val selections = mutableMapOf<String, SkillPackageKey>()

    suspend fun importZip(id: SkillInstallationId, open: () -> InputStream): SkillPackageMetadata = observed("import", id) {
        mutex.withLock {
            withInventory { inventory ->
                val approvals = files.approvals()
                files.importZip(id, open) { staged -> service(mapOf(id to staged), inventory, approvals).inspect(id) }
            }
        }
    }

    suspend fun list(): SkillPackageListing = observed("list") {
        mutex.withLock { withInventory { service(files.installed(), it).list() } }
    }

    suspend fun inspect(id: SkillInstallationId): SkillPackageMetadata = observed("inspect", id) {
        mutex.withLock { withInventory { service(files.installed(id), it).inspect(id) } }
    }

    suspend fun setTrust(key: SkillPackageKey, allow: Boolean): SkillTrust =
        observed(if (allow) "approve" else "revoke", key.installationId) {
            mutex.withLock {
                runInterruptible(Dispatchers.IO) {
                    service(files.installed(key.installationId), noInventory).approval.setTrust(key, allow)
                }
            }
        }

    suspend fun select(sessionId: String, key: SkillPackageKey?) {
        requireSkillSessionId(sessionId)
        observed(if (key == null) "clear_selection" else "select", key?.installationId, sessionId) {
            mutex.withLock {
                if (key == null) {
                    selections.remove(sessionId)
                } else {
                    withInventory { service(files.installed(key.installationId), it).requireSelectable(key) }
                    selections[sessionId] = key
                }
            }
        }
    }

    suspend fun selectedBody(sessionId: String): SkillBody? {
        requireSkillSessionId(sessionId)
        return mutex.withLock {
            val key = selections[sessionId] ?: return@withLock null
            observed("selected_body", key.installationId, sessionId) {
                withInventory { inventory ->
                    val packages = service(files.installed(key.installationId), inventory)
                    packages.requireSelectable(key)
                    packages.loadBody(key)
                }
            }
        }
    }

    private fun SkillPackageService.requireSelectable(key: SkillPackageKey) {
        val metadata = inspect(key.installationId)
        if (key != metadata.key) throw SkillPackageException(STALE_SELECTION)
        if (metadata.trust != SkillTrust.TRUSTED) throw SkillPackageException(NOT_TRUSTED)
        if (!metadata.plan.satisfied) throw SkillPackageException(UNSATISFIED_REQUIREMENTS)
    }

    private fun service(
        archives: Map<SkillInstallationId, File>,
        inventory: SkillDependencyInventory,
        approvals: FileSkillTrustStore = files.approvals(),
    ) = SkillPackageService(ZipSkillPackageSource(archives, ::CheckedZipArchive), inventory, approvals, partners, logger)

    private suspend fun <T> withInventory(block: (SkillDependencyInventory) -> T): T = withContext(Dispatchers.IO) {
        val inventory = try {
            readInventory()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: InterruptedException) {
            throw cancelled
        } catch (_: Exception) {
            throw SkillPackageException(INVENTORY_UNAVAILABLE)
        }
        runInterruptible { block(inventory) }
    }

    private suspend fun <T> observed(
        phase: String,
        id: SkillInstallationId? = null,
        sessionId: String? = null,
        block: suspend () -> T,
    ): T {
        val started = System.nanoTime()
        var result = "failed"
        try {
            return block().also { result = "ok" }
        } catch (failure: SkillPackageException) {
            result = failure.problem.name
            throw failure
        } catch (cancelled: CancellationException) {
            result = "cancelled"
            throw cancelled
        } catch (cancelled: InterruptedException) {
            result = "cancelled"
            throw cancelled
        } finally {
            record(phase, id, sessionId, result, started)
        }
    }

    private fun record(phase: String, id: SkillInstallationId?, sessionId: String?, result: String, started: Long) {
        val fields = JsonValue.Object.Builder()
            .put("phase", phase)
            .put("result", result)
            .put("duration_ms", (System.nanoTime() - started) / 1_000_000L)
        id?.let { fields.put("installation_id_sha256", Digests.sha256HexUtf8(it.value)) }
        sessionId?.let { fields.put("session_id_sha256", Digests.sha256HexUtf8(it)) }
        if (result == "ok") logger.debug("skills.local", fields.build()) else logger.warn("skills.local", fields = fields.build())
    }

    private companion object {
        val noInventory = SkillDependencyInventory { _, _ -> false }
    }
}

// Same identity format as ChatGenerationRequest.
private val skillSessionPattern = Regex("(?:sess_|agent_|subagent_)[A-Za-z0-9_-]{1,120}")

internal fun requireSkillSessionId(sessionId: String) {
    if (!skillSessionPattern.matches(sessionId)) throw SkillPackageException(INVALID_SESSION)
}
