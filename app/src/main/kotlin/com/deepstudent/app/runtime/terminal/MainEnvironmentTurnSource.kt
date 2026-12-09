package com.deepstudent.app.runtime.terminal

import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.app.runtime.agent.MainScopedChatTool
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.environments.api.EnvironmentCommandException
import com.deepstudent.features.environments.api.EnvironmentFailureCode
import com.deepstudent.features.environments.api.EnvironmentPackagePlan
import com.deepstudent.features.environments.api.EnvironmentPackagePlans
import com.deepstudent.features.environments.api.EnvironmentPackageResult
import com.deepstudent.features.environments.api.EnvironmentPackageTarget
import com.deepstudent.features.environments.api.PackageReceipt
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolDispatchCodes
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import kotlinx.coroutines.CancellationException

internal class MainEnvironmentTurnSource(
    private val upstream: MainChatTurnSource,
    private val ports: MainAgentDevicePorts,
    private val logger: Logger,
) : MainChatTurnSource {
    override suspend fun capture(plan: ChatGenerationPlan, slot: ChatGenerationSlot): MainChatTurnFeatures {
        val base = upstream.capture(plan, slot)
        if (!plan.activeDeviceConversation()) return base
        val captured = capturePlans()
        val tools = if (captured == null) listOf(PackageTool.PLAN) else PackageTool.entries
        return MainChatTurnFeatures(
            base.projectInstructions,
            base.additionalReferences,
            base.scopedTools + tools.map { scopedTool(it, captured, plan, slot) },
        )
    }

    private suspend fun capturePlans(): CapturedPackages? = try {
        ports.packagePlans()?.let { port ->
            val plans = RECIPE_IDS.associateWith { port.planPackage(it) }
            val target = plans.values.map(EnvironmentPackagePlan::target).distinct().singleOrNull()
            target?.let { CapturedPackages(port, plans, it) }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    }

    private fun scopedTool(
        tool: PackageTool,
        captured: CapturedPackages?,
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
    ): MainScopedChatTool {
        val target = captured?.target
        val identity = JsonValue.array(
            listOf(plan.request.sessionId, target?.rootfsId.orEmpty(), target?.generation.orEmpty()).map(JsonValue::text),
        )
        val resource = "environment.${Digests.sha256HexUtf8(identity.canonical())}"
        val binding = ToolBinding(ToolTarget.LINUX, GUEST_UID, resource, tool.durationMillis, PACKAGE_OUTPUT_BYTES)
        return MainScopedChatTool(tool.descriptor, binding, { input -> review(tool, captured, input.deviceArgument(RECIPE)) }) { run ->
            run.requireDeviceTurn(plan, slot)
            ToolHandler { input -> execute(run.taskContext.taskId, tool, captured, input.deviceArgument(RECIPE)) }
        }
    }

    private fun review(tool: PackageTool, captured: CapturedPackages?, recipe: String): String {
        val plan = captured?.plans?.get(recipe) ?: return "查看 Linux 配方 $recipe。$PREPARE_ENVIRONMENT"
        val identity = "Linux UID $GUEST_UID（Android owner UID ${ports.ownerUid}），" +
            "rootfs ${plan.rootfsId}，generation ${plan.generation}"
        if (tool == PackageTool.PLAN) return "查看配方：$recipe\n$identity"
        return buildString {
            appendLine("安装配方：$recipe")
            appendLine(identity)
            appendLine("最小可用空间：${plan.minimumFreeBytes} 字节")
            appendLine("APT：${plan.aptPackages.joinToString()}")
            append("venv：${plan.pipRequirements.entries.joinToString { (name, version) -> "$name==$version" }.ifEmpty { "无" }}")
        }
    }

    private suspend fun execute(task: TaskId, tool: PackageTool, captured: CapturedPackages?, recipe: String): ToolHandlerResult {
        val started = System.nanoTime()
        var result = ToolDispatchCodes.EXECUTION_FAILED
        var job: String? = null
        try {
            if (captured == null) {
                result = ToolDispatchCodes.TARGET_UNAVAILABLE
                return ToolHandlerResult.Failure(result)
            }
            val selected = captured.plans.getValue(recipe)
            if (tool == PackageTool.PLAN) {
                result = "planned"
                return ToolHandlerResult.Success(selected.toOutput())
            }
            val reply = captured.port.installPlannedPackage(selected).toReply()
            job = reply.taskId
            result = reply.status
            return ToolHandlerResult.Success(reply.toOutput())
        } catch (cancelled: CancellationException) {
            result = "CANCELLED"
            throw cancelled
        } catch (failure: EnvironmentCommandException) {
            result = if (failure.failure.code == EnvironmentFailureCode.CORRUPT_STATE) {
                ToolDispatchCodes.BINDING_CHANGED
            } else {
                failure.failure.code.name
            }
            return ToolHandlerResult.Failure(result)
        } finally {
            traceDeviceTool(logger, task, ToolTarget.LINUX, tool.action, result, started, job)
        }
    }
}

private class CapturedPackages(
    val port: EnvironmentPackagePlans,
    val plans: Map<String, EnvironmentPackagePlan>,
    val target: EnvironmentPackageTarget,
)

private enum class PackageTool(val action: String, description: String, val durationMillis: Long, access: ToolAccess) {
    PLAN("plan", "Read the declared Linux package plan. On TARGET_UNAVAILABLE: $PREPARE_ENVIRONMENT", 15_000L, ToolAccess.READ),
    INSTALL(
        "install",
        "Install the captured Linux package recipe after confirmation and return its measured receipt.",
        ToolBinding.MAX_DURATION_MILLIS,
        ToolAccess.WRITE,
    ),
    ;

    val descriptor = ToolDescriptor(
        "builtin-environment_package_$action",
        "builtin",
        1,
        description,
        ToolSchema.closedObject(
            mapOf(
                RECIPE to JsonValue.obj(
                    "type" to JsonValue.text("string"),
                    "enum" to JsonValue.array(RECIPE_IDS.map(JsonValue::text)),
                ),
            ),
            setOf(RECIPE),
        ) { (it[RECIPE] as? JsonValue.Text)?.value in RECIPE_IDS },
        ToolPolicy(
            "environment.package.$action",
            setOf(ToolTarget.LINUX),
            access,
            if (access == ToolAccess.READ) ToolSensitivity.MEDIUM else ToolSensitivity.HIGH,
            if (access == ToolAccess.READ) ToolProvenance.LOCAL else ToolProvenance.EXTERNAL,
        ),
    )
}

private fun EnvironmentPackagePlan.toOutput() = JsonValue.Object.Builder()
    .put("recipeId", recipeId)
    .put("rootfsId", rootfsId)
    .put("generation", generation)
    .put("kind", kind.name)
    .put("minimumFreeBytes", minimumFreeBytes)
    .put("aptPackages", JsonValue.array(aptPackages.map(JsonValue::text)))
    .put("pipRequirements", JsonValue.Object.from(pipRequirements.mapValues { JsonValue.text(it.value) }))
    .put("installedReceipt", installedReceipt?.toOutput() ?: JsonValue.Null)
    .build()

private data class PackageInstallReply(val status: String, val taskId: String?, val receipt: PackageReceipt) {
    fun toOutput() = JsonValue.Object.Builder()
        .put("status", status)
        .put("taskId", taskId?.let(JsonValue::text) ?: JsonValue.Null)
        .put("receipt", receipt.toOutput())
        .build()
}

private fun EnvironmentPackageResult.toReply(): PackageInstallReply = when (this) {
    is EnvironmentPackageResult.Installed -> PackageInstallReply("installed", taskId.value, receipt)
    is EnvironmentPackageResult.AlreadyInstalled -> PackageInstallReply("already_installed", null, receipt)
}

private fun PackageReceipt.toOutput() = JsonValue.Object.Builder()
    .put("recipeId", recipeId)
    .put("installedAt", installedAt)
    .put(
        "versions",
        JsonValue.array(
            versions.map { measured ->
                JsonValue.Object.Builder()
                    .put("name", measured.name)
                    .put("version", measured.version)
                    .put("source", measured.source)
                    .build()
            },
        ),
    )
    .build()

private val RECIPE_IDS = setOf("git", "project-venv")
private const val RECIPE = "recipe_id"
private const val PREPARE_ENVIRONMENT = "请在工作台的「环境安装」准备 Linux 环境后重试。"
private const val GUEST_UID = 0
private const val PACKAGE_OUTPUT_BYTES = 16_384
