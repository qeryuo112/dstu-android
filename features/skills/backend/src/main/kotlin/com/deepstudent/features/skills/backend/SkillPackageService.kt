package com.deepstudent.features.skills.backend

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.skills.api.SkillApproval
import com.deepstudent.features.skills.api.SkillBody
import com.deepstudent.features.skills.api.SkillDependencyInventory
import com.deepstudent.features.skills.api.SkillDependencyPartners
import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageKey
import com.deepstudent.features.skills.api.SkillPackageListing
import com.deepstudent.features.skills.api.SkillPackageMetadata
import com.deepstudent.features.skills.api.SkillPackagePath
import com.deepstudent.features.skills.api.SkillPackageProblem.FILE_NOT_FOUND
import com.deepstudent.features.skills.api.SkillPackageProblem.NOT_TRUSTED
import com.deepstudent.features.skills.api.SkillPackageProblem.STALE_SELECTION
import com.deepstudent.features.skills.api.SkillPackageRejection
import com.deepstudent.features.skills.api.SkillPackages
import com.deepstudent.features.skills.api.SkillTrust
import kotlin.coroutines.cancellation.CancellationException

class SkillPackageService(
    private val source: SkillPackageSource,
    inventory: SkillDependencyInventory,
    private val trustStore: SkillTrustStore,
    partners: SkillDependencyPartners,
    private val logger: Logger = NoopLogger,
) : SkillPackages {
    private val planner = SkillInstallPlanner(inventory, partners)
    val approval: SkillApproval = SkillApproval(::setTrust)

    override fun list(): SkillPackageListing {
        val packages = mutableListOf<SkillPackageMetadata>()
        val rejected = mutableListOf<SkillPackageRejection>()
        for (installation in source.installations()) {
            try {
                packages += inspect(installation)
            } catch (failure: SkillPackageException) {
                rejected += SkillPackageRejection(installation, failure.problem)
            }
        }
        return SkillPackageListing(packages.toList(), rejected.toList())
    }

    override fun inspect(installationId: SkillInstallationId): SkillPackageMetadata = observed(installationId, "inspect") {
        val snapshot = scan(installationId, null, includeBody = false)
        val key = snapshot.key(installationId)
        val manifest = snapshot.manifest.manifest
        SkillPackageMetadata(key, manifest, planner.plan(manifest.requires), trust(key))
    }

    override fun loadBody(selection: SkillPackageKey): SkillBody = observed(selection.installationId, "load_body") {
        val scanned = scan(selection.installationId, null, includeBody = true)
        requireTrusted(selection, scanned)
        SkillBody(selection, checkNotNull(scanned.manifest.body))
    }

    override fun readTrustedFile(selection: SkillPackageKey, path: SkillPackagePath): ByteArray =
        observed(selection.installationId, "read_file") {
            val scanned = scan(selection.installationId, path, includeBody = false)
            requireTrusted(selection, scanned)
            scanned.selectedFile ?: throw SkillPackageException(FILE_NOT_FOUND)
        }

    private fun setTrust(selection: SkillPackageKey, approved: Boolean): SkillTrust =
        observed(selection.installationId, if (approved) "approve" else "revoke") {
            val scanned = scan(selection.installationId, null, includeBody = false)
            requireCurrent(selection, scanned)
            checkSkillCancellation()
            trustStore.setApproval(selection, approved)
            if (approved) SkillTrust.TRUSTED else SkillTrust.UNTRUSTED
        }

    private fun scan(installation: SkillInstallationId, path: SkillPackagePath?, includeBody: Boolean) =
        source.scan(installation, path) { SkillManifestReader.read(it, includeBody) }

    private fun SkillPackageScan<SkillDocument>.key(installation: SkillInstallationId) =
        SkillPackageKey(installation, manifest.manifest.name, packageSha256)

    private fun requireCurrent(selection: SkillPackageKey, scanned: SkillPackageScan<SkillDocument>) {
        if (selection != scanned.key(selection.installationId)) throw SkillPackageException(STALE_SELECTION)
    }

    private fun requireTrusted(selection: SkillPackageKey, scanned: SkillPackageScan<SkillDocument>) {
        requireCurrent(selection, scanned)
        if (trust(selection) != SkillTrust.TRUSTED) throw SkillPackageException(NOT_TRUSTED)
    }

    private fun trust(key: SkillPackageKey): SkillTrust = if (trustStore.isApproved(key)) SkillTrust.TRUSTED else SkillTrust.UNTRUSTED

    private inline fun <T> observed(id: SkillInstallationId, phase: String, block: () -> T): T {
        val started = System.nanoTime()
        try {
            checkSkillCancellation()
            return block().also { record(id, phase, "ok", started) }
        } catch (failure: SkillPackageException) {
            record(id, phase, failure.problem.name, started)
            throw failure
        } catch (cancelled: CancellationException) {
            record(id, phase, "cancelled", started)
            throw cancelled
        } catch (cancelled: InterruptedException) {
            record(id, phase, "cancelled", started)
            throw cancelled
        }
    }

    private fun record(id: SkillInstallationId, phase: String, result: String, started: Long) {
        val fields = JsonValue.Object.Builder()
            .put("installation_id_sha256", Digests.sha256HexUtf8(id.value))
            .put("phase", phase)
            .put("result", result)
            .put("duration_ms", (System.nanoTime() - started) / 1_000_000L)
            .build()
        logger.log(LogRecord(if (result == "ok") LogLevel.DEBUG else LogLevel.WARN, "skills.package", fields = fields))
    }
}
