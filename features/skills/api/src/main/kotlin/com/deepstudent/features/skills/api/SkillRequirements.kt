package com.deepstudent.features.skills.api

data class SkillRequirements(val bins: List<String>, val env: List<String>, val pythonPackages: List<String>)

enum class SkillDependencyKind { BIN, ENV, PYTHON_PACKAGE }

/** Presence only, using the inventory already authorized by the host. Never request environment values. */
fun interface SkillDependencyInventory {
    fun isPresent(kind: SkillDependencyKind, name: String): Boolean
}

@JvmInline
value class SkillInstallPartner(val value: String) {
    init {
        require(Regex("[A-Za-z0-9_-]{1,128}").matches(value)) { "Invalid skill dependency partner ID" }
    }
}

data class SkillDependencyPartners(val bins: SkillInstallPartner, val pythonPackages: SkillInstallPartner)

data class SkillInstallSuggestion(val kind: SkillDependencyKind, val name: String, val partner: SkillInstallPartner)

/** Suggestions await approval; this value does not install or run anything. */
data class SkillInstallPlan(
    val missingBins: List<SkillInstallSuggestion>,
    val environmentToConfigure: List<String>,
    val missingPythonPackages: List<SkillInstallSuggestion>,
) {
    val satisfied: Boolean
        get() = missingBins.isEmpty() && environmentToConfigure.isEmpty() && missingPythonPackages.isEmpty()
}
