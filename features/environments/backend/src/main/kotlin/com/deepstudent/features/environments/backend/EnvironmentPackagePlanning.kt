package com.deepstudent.features.environments.backend

import com.deepstudent.features.environments.api.EnvironmentCatalog
import com.deepstudent.features.environments.api.EnvironmentCommandException
import com.deepstudent.features.environments.api.EnvironmentFailure
import com.deepstudent.features.environments.api.EnvironmentFailureCode
import com.deepstudent.features.environments.api.EnvironmentPackagePlan
import com.deepstudent.features.environments.api.EnvironmentPackageTarget
import com.deepstudent.features.environments.api.EnvironmentPhase
import com.deepstudent.features.environments.api.EnvironmentSnapshot
import com.deepstudent.features.environments.api.PackageReceipt
import java.util.Collections

internal object EnvironmentPackagePlanning {
    fun recipe(id: String): PackageRecipe = PackageRecipeCatalog.all.firstOrNull { it.id == id }
        ?: reject(EnvironmentFailureCode.PACKAGE_INSTALL_FAILED, "unknown environment package recipe")

    fun create(recipe: PackageRecipe, snapshot: EnvironmentSnapshot, journal: EnvironmentJournal?): EnvironmentPackagePlan {
        val target = journal?.let(::readyTarget) ?: requireReadyGuest()
        if (snapshot.phase != EnvironmentPhase.READY || snapshot.rootfsId != target.rootfsId ||
            snapshot.activeGeneration != target.generation
        ) {
            requireReadyGuest()
        }
        return EnvironmentPackagePlan(
            recipeId = recipe.id,
            target = target,
            kind = recipe.kind,
            minimumFreeBytes = recipe.minimumFreeBytes,
            aptPackages = Collections.unmodifiableList(ArrayList(recipe.aptPackages)),
            pipRequirements = Collections.unmodifiableMap(recipe.pipRequirements.associate { it.name to it.version }),
            venvPath = recipe.venvPath,
            installedReceipt = journal.receipts[recipe.id]?.let { validatedReceipt(recipe, it) },
        )
    }

    fun requireCanonical(canonical: EnvironmentPackagePlan, supplied: EnvironmentPackagePlan) {
        // A receipt may have been committed after planning; never trust one supplied by the caller.
        if (canonical.copy(installedReceipt = null) != supplied.copy(installedReceipt = null) ||
            (supplied.installedReceipt != null && canonical.installedReceipt != supplied.installedReceipt)
        ) {
            rejectStale()
        }
    }

    fun requireTarget(journal: EnvironmentJournal, target: EnvironmentPackageTarget) {
        if (readyTarget(journal) != target) rejectStale()
    }

    fun receiptSnapshot(receipt: PackageReceipt): PackageReceipt =
        receipt.copy(versions = Collections.unmodifiableList(ArrayList(receipt.versions)))

    private fun readyTarget(journal: EnvironmentJournal): EnvironmentPackageTarget? {
        if (journal.checkpoint != EnvironmentCheckpoint.DONE || journal.failure != null || journal.pendingRecipeId != null) {
            return null
        }
        return guestTarget(journal)
    }

    private fun guestTarget(journal: EnvironmentJournal): EnvironmentPackageTarget? {
        val manifest = journal.rootfsId?.let(EnvironmentCatalog::find) ?: return null
        val generation = journal.activeGeneration ?: return null
        if (journal.generationId != generation || journal.rootfsSha256 != manifest.sha256) return null
        return EnvironmentPackageTarget(manifest.id, generation)
    }

    private fun validatedReceipt(recipe: PackageRecipe, receipt: PackageReceipt): PackageReceipt {
        try {
            PackageReceiptPolicy.requireValid(recipe, receipt)
        } catch (_: RuntimeException) {
            reject(EnvironmentFailureCode.CORRUPT_STATE, "environment package receipt is invalid", recoverable = false)
        }
        return receiptSnapshot(receipt)
    }

    private fun requireReadyGuest(): Nothing = reject(
        EnvironmentFailureCode.CORRUPT_STATE,
        "a ready Linux guest is required to plan or install packages",
    )

    private fun rejectStale(): Nothing = reject(
        EnvironmentFailureCode.CORRUPT_STATE,
        "package plan no longer matches the current Linux guest; create a new plan",
    )

    private fun reject(code: EnvironmentFailureCode, message: String, recoverable: Boolean = true): Nothing {
        EnvironmentLog.event("package-plan-rejected", "code=$code")
        throw EnvironmentCommandException(EnvironmentFailure(code, message, recoverable))
    }
}
