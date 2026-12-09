package com.deepstudent.features.environments.api

interface EnvironmentPackagePlans {
    suspend fun planPackage(recipeId: String): EnvironmentPackagePlan

    suspend fun installPlannedPackage(plan: EnvironmentPackagePlan): EnvironmentPackageResult
}

data class EnvironmentPackageTarget(val rootfsId: String, val generation: String)

data class EnvironmentPackagePlan(
    val recipeId: String,
    val target: EnvironmentPackageTarget,
    val kind: PackageKind,
    val minimumFreeBytes: Long,
    val aptPackages: List<String>,
    val pipRequirements: Map<String, String>,
    val venvPath: String?,
    val installedReceipt: PackageReceipt? = null,
) {
    val rootfsId: String get() = target.rootfsId
    val generation: String get() = target.generation
}

sealed interface EnvironmentPackageResult {
    data class Installed(val taskId: EnvironmentTaskId, val receipt: PackageReceipt) : EnvironmentPackageResult
    data class AlreadyInstalled(val receipt: PackageReceipt) : EnvironmentPackageResult
}
