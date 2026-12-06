package com.deepstudent.app.runtime.goal

import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainScopedChatTool
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.goal.ChatGoal
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationRunScope
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.chat.backend.context.InjectedContext
import com.deepstudent.features.chat.backend.goal.ChatGoalPrompts
import com.deepstudent.features.chat.backend.goal.ChatGoalRules
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import kotlinx.coroutines.CancellationException

internal class MainGoalTurnSource(private val owner: MainChatGoals) {
    fun append(base: MainChatTurnFeatures, plan: ChatGenerationPlan, slot: ChatGenerationSlot): MainChatTurnFeatures {
        val turn = plan.goal ?: return base
        val reference = turn.goal?.let {
            InjectedContext.FormattedBlock.Text(ChatGoalPrompts.reference(it, turn.wake, InjectedContext::escapeXmlContent))
        }
        val descriptors = if (slot.index == 0) {
            listOf(MainGoalTools.get, MainGoalTools.update) + if (turn.creation != null) listOf(MainGoalTools.create) else emptyList()
        } else {
            emptyList()
        }
        val tools = descriptors.map { descriptor ->
            MainScopedChatTool(descriptor, "chat.goal.${Digests.sha256HexUtf8(plan.request.sessionId)}") { scope ->
                handler(descriptor.name, plan, slot, scope)
            }
        }
        return MainChatTurnFeatures(
            base.projectInstructions,
            base.additionalReferences + listOfNotNull(reference),
            base.scopedTools + tools,
        )
    }

    private fun handler(name: String, plan: ChatGenerationPlan, slot: ChatGenerationSlot, scope: ChatGenerationRunScope) =
        ToolHandler { arguments ->
            if (scope.taskContext.taskId != plan.attempt.taskId || scope.taskContext.generation != plan.attempt.generation ||
                scope.variantId != slot.id
            ) {
                ToolHandlerResult.Failure("GOAL_NOT_OWNED")
            } else {
                invoke(name, plan, slot, arguments as JsonValue.Object)
            }
        }

    private suspend fun invoke(
        name: String,
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        args: JsonValue.Object,
    ): ToolHandlerResult = try {
        val goal = when (name) {
            "goal_get" -> owner.commands.get(plan, slot.id)

            "goal_update" -> owner.commands.update(
                plan,
                slot.id,
                ChatGoalStatus.entries.single {
                    it.wire == (args["status"] as JsonValue.Text).value
                },
                SystemWallClock.now(),
            )

            "goal_create" -> owner.commands.create(
                plan,
                slot.id,
                (args["objective"] as JsonValue.Text).value,
                (args["token_budget"] as? JsonValue.Number)?.asLongOrNull(),
                SystemWallClock.now(),
            )

            else -> error("unregistered goal tool")
        }
        if (name != "goal_get") owner.store.refresh()
        ToolHandlerResult.Success(JsonValue.Object.Builder().put("goal", goal?.privateJson() ?: JsonValue.Null).build())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        ToolHandlerResult.Failure("GOAL_COMMAND_REJECTED")
    }
}

private object MainGoalTools {
    val get =
        descriptor(
            "goal_get",
            "Read the current local session goal",
            ToolAccess.READ,
            ToolSchema.closedObject(emptyMap(), emptySet()) {
                true
            },
        )
    val update = descriptor(
        "goal_update",
        "Mark the current goal complete only after evidence, blocked, or waiting_user",
        ToolAccess.WRITE,
        ToolSchema.closedObject(
            mapOf(
                "status" to
                    JsonValue.obj(
                        "type" to JsonValue.text("string"),
                        "enum" to JsonValue.array(ChatGoalRules.modelStatuses.map { JsonValue.text(it.wire) }),
                    ),
            ),
            setOf("status"),
        ) { args -> ChatGoalRules.modelStatuses.any { it.wire == (args["status"] as? JsonValue.Text)?.value } },
    )
    val create = descriptor(
        "goal_create",
        "Create only the goal explicitly requested by the user, with only their authorized budget",
        ToolAccess.WRITE,
        ToolSchema.closedObject(
            mapOf(
                "objective" to JsonValue.Object.Builder().put("type", "string").put("minLength", 1).put("maxLength", 32768).build(),
                "token_budget" to JsonValue.obj("type" to JsonValue.array(listOf(JsonValue.text("integer"), JsonValue.text("null")))),
            ),
            setOf("objective"),
        ) { args ->
            val objective = (args["objective"] as? JsonValue.Text)?.value
            val budget = args["token_budget"]
            objective != null && runCatching { ChatGoalRules.objective(objective) }.isSuccess &&
                (
                    budget == null || budget == JsonValue.Null || (
                        budget is JsonValue.Number && budget.asLongOrNull()?.let {
                            it > 0
                        } == true
                        )
                    )
        },
    )

    private fun descriptor(name: String, description: String, access: ToolAccess, schema: ToolSchema) = ToolDescriptor(
        name,
        "chat.goal",
        1,
        description,
        schema,
        ToolPolicy("chat.goal", setOf(ToolTarget.APP), access, ToolSensitivity.MEDIUM, ToolProvenance.LOCAL),
    )
}

private fun ChatGoal.privateJson(): JsonValue.Object = JsonValue.Object.Builder()
    .put("goal_id", goalId).put("objective", objective).put("status", status.wire)
    .put("token_budget", accounting.tokenBudget?.let(JsonValue::integer) ?: JsonValue.Null)
    .put("tokens_used", accounting.tokensUsed).put("time_used_seconds", accounting.timeUsedSeconds)
    .put("continuation_count", accounting.continuationCount).build()
