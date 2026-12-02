package com.deepstudent.features.skills.backend

import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageKey
import com.deepstudent.features.skills.api.SkillPackagePath
import com.deepstudent.features.skills.api.SkillPackageSha256
import java.io.InputStream

/** Host infrastructure port; a scan validates and hashes one coherent byte stream per member. */
interface SkillPackageSource {
    fun installations(): List<SkillInstallationId>
    fun <T : Any> scan(
        installationId: SkillInstallationId,
        selectFile: SkillPackagePath?,
        readManifest: (InputStream) -> T,
    ): SkillPackageScan<T>
}

class SkillPackageScan<T>(val packageSha256: SkillPackageSha256, val manifest: T, val selectedFile: ByteArray?)

/** Local approvals are never imported from a portable package or synchronized data. */
interface SkillTrustStore {
    fun isApproved(key: SkillPackageKey): Boolean
    fun setApproval(key: SkillPackageKey, approved: Boolean)
}

internal fun checkSkillCancellation() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Skill package operation cancelled")
}
