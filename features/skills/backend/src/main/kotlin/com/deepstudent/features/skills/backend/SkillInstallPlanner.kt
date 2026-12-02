package com.deepstudent.features.skills.backend

import com.deepstudent.features.skills.api.SkillDependencyInventory
import com.deepstudent.features.skills.api.SkillDependencyKind
import com.deepstudent.features.skills.api.SkillDependencyPartners
import com.deepstudent.features.skills.api.SkillInstallPartner
import com.deepstudent.features.skills.api.SkillInstallPlan
import com.deepstudent.features.skills.api.SkillInstallSuggestion
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageProblem.INVENTORY_UNAVAILABLE
import com.deepstudent.features.skills.api.SkillRequirements
import kotlin.coroutines.cancellation.CancellationException

internal class SkillInstallPlanner(private val inventory: SkillDependencyInventory, private val partners: SkillDependencyPartners) {
    fun plan(requires: SkillRequirements): SkillInstallPlan = SkillInstallPlan(
        suggestions(requires.bins, SkillDependencyKind.BIN, partners.bins),
        missing(requires.env, SkillDependencyKind.ENV),
        suggestions(requires.pythonPackages, SkillDependencyKind.PYTHON_PACKAGE, partners.pythonPackages),
    )

    private fun suggestions(names: List<String>, kind: SkillDependencyKind, partner: SkillInstallPartner) =
        missing(names, kind).map { SkillInstallSuggestion(kind, it, partner) }

    private fun missing(names: List<String>, kind: SkillDependencyKind) = names.filterNot { name ->
        checkSkillCancellation()
        try {
            inventory.isPresent(kind, name)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: InterruptedException) {
            throw cancelled
        } catch (_: Exception) {
            throw SkillPackageException(INVENTORY_UNAVAILABLE)
        }
    }
}
