package com.deepstudent.app.runtime.skills

import com.deepstudent.app.DstuApplication
import com.deepstudent.app.environments.MainEnvironmentFactory
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.app.storage.MainStorageResources
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.environments.api.PackageReceipt
import com.deepstudent.features.environments.data.readInstalledEnvironmentReceipts
import com.deepstudent.features.skills.api.SkillDependencyInventory
import com.deepstudent.features.skills.api.SkillDependencyKind
import com.deepstudent.features.skills.api.SkillDependencyPartners
import com.deepstudent.features.skills.api.SkillInstallPartner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.File

internal fun DstuApplication.runtimeSkills(storage: MainStorageResources): MainLocalSkills = localSkillsForActiveStorage(
    storage.activeRoot,
    noBackupFilesDir,
    MainEnvironmentFactory.baseDirectory(this),
    AndroidOperationLogger,
)

internal fun localSkillsForActiveStorage(activeRoot: File, noBackupRoot: File, environmentBase: File, logger: Logger): MainLocalSkills {
    val storage = activeRoot.canonicalFile
    val slot = Digests.sha256HexUtf8(storage.path)
    return MainLocalSkills(
        installationRoot = storage.resolve("s320-skills"),
        trustRoot = noBackupRoot.canonicalFile.resolve("s320-trust-$slot"),
        readInventory = { runInterruptible(Dispatchers.IO) { skillInventory(readInstalledEnvironmentReceipts(environmentBase)) } },
        partners = SkillDependencyPartners(SkillInstallPartner("environment-apt"), SkillInstallPartner("project-venv")),
        logger = logger,
    )
}

private fun skillInventory(receipts: List<PackageReceipt>): SkillDependencyInventory {
    val binaries = buildSet {
        if (receipts.hasAptVersion("git", "git")) add("git")
        if (receipts.hasAptVersion("project-venv", "python3")) add("python3")
    }
    val python = receipts.flatMap { it.versions }.filter { it.source == "venv" }.map { it.name }.toSet()
    return SkillDependencyInventory { kind, name ->
        when (kind) {
            SkillDependencyKind.BIN -> name in binaries
            SkillDependencyKind.PYTHON_PACKAGE -> name in python
            SkillDependencyKind.ENV -> false
        }
    }
}

private fun List<PackageReceipt>.hasAptVersion(recipe: String, name: String): Boolean =
    any { receipt -> receipt.recipeId == recipe && receipt.versions.any { it.name == name && it.source == "apt" } }
