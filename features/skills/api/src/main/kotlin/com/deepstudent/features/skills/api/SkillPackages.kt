package com.deepstudent.features.skills.api

interface SkillPackages {
    fun list(): SkillPackageListing
    fun inspect(installationId: SkillInstallationId): SkillPackageMetadata
    fun loadBody(selection: SkillPackageKey): SkillBody
    fun readTrustedFile(selection: SkillPackageKey, path: SkillPackagePath): ByteArray
}

/** Host approval command, separate from the read surface available to package consumers. */
fun interface SkillApproval {
    fun setTrust(selection: SkillPackageKey, approved: Boolean): SkillTrust
}

data class SkillPackageListing(val packages: List<SkillPackageMetadata>, val rejected: List<SkillPackageRejection>)
data class SkillPackageRejection(val installationId: SkillInstallationId, val problem: SkillPackageProblem)

data class SkillManifest(val name: SkillManifestId, val description: String, val version: String?, val requires: SkillRequirements)

data class SkillPackageMetadata(val key: SkillPackageKey, val manifest: SkillManifest, val plan: SkillInstallPlan, val trust: SkillTrust)

class SkillBody(val source: SkillPackageKey, val text: String)

enum class SkillTrust { UNTRUSTED, TRUSTED }

enum class SkillPackageProblem {
    UNKNOWN_INSTALLATION,
    INVALID_ARCHIVE,
    INVALID_MANIFEST,
    STALE_SELECTION,
    NOT_TRUSTED,
    FILE_NOT_FOUND,
    INVENTORY_UNAVAILABLE,
    TRUST_STORE_UNAVAILABLE,
    INSTALLATION_STORE_UNAVAILABLE,
    UNSATISFIED_REQUIREMENTS,
    INVALID_SESSION,
    BODY_LIMIT_EXCEEDED,
}

class SkillPackageException(val problem: SkillPackageProblem) : IllegalStateException(problem.name)
