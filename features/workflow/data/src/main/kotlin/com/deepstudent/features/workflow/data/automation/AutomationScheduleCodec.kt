package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind

object AutomationScheduleCodec {
    private val KINDS = mapOf(
        "daily" to AutomationScheduleKind.DAILY,
        "weekly" to AutomationScheduleKind.WEEKLY,
        "weekdays" to AutomationScheduleKind.WEEKDAYS,
        "monthly" to AutomationScheduleKind.MONTHLY,
        "interval" to AutomationScheduleKind.INTERVAL,
        "once" to AutomationScheduleKind.ONCE,
    )
    private val KIND_NAMES = KINDS.entries.associate { (name, kind) -> kind to name }
    private val FIELDS = listOf("kind", "time", "weekday", "weekdays", "day_of_month", "interval_minutes", "date", "timezone")
    private const val U8_MAX = 255L
    private const val U32_MAX = 4_294_967_295L

    fun encode(schedule: AutomationSchedule): String {
        val kind = KIND_NAMES[schedule.kind] ?: invalid()
        val builder = JsonValue.Object.Builder()
            .put("kind", kind)
            .put("time", schedule.time)
        schedule.weekday?.let { builder.put("weekday", it.toLong()) }
        schedule.weekdays?.let { days -> builder.put("weekdays", JsonValue.array(days.map { JsonValue.integer(it.toLong()) })) }
        schedule.dayOfMonth?.let { builder.put("day_of_month", it.toLong()) }
        schedule.intervalMinutes?.let { builder.put("interval_minutes", it.toLong()) }
        schedule.date?.let { builder.put("date", it) }
        schedule.timezone?.let { builder.put("timezone", it) }
        return builder.build().literal()
    }

    fun decode(raw: String): AutomationSchedule = when (val value = parse(raw)) {
        is JsonValue.Object -> decodeObject(value)
        is JsonValue.Array -> decodeSequence(value)
        else -> invalid()
    }

    private fun parse(raw: String): JsonValue = try {
        JsonValue.parse(raw)
    } catch (failure: DstuException) {
        invalid()
    } catch (failure: IllegalArgumentException) {
        invalid()
    }

    private fun decodeObject(value: JsonValue.Object): AutomationSchedule {
        val kindValue = value["kind"] ?: invalid()
        val kind = decodeKind(kindValue)
        return AutomationSchedule(
            kind = kind,
            time = timeDefault(value["time"]),
            weekday = optionalU8(value["weekday"]),
            weekdays = optionalWeekdays(value["weekdays"]),
            dayOfMonth = optionalU8(value["day_of_month"]),
            intervalMinutes = optionalU32(value["interval_minutes"]),
            date = nullableString(value["date"]),
            timezone = nullableString(value["timezone"]),
        )
    }

    private fun decodeSequence(value: JsonValue.Array): AutomationSchedule {
        val items = value.values
        if (items.size < 3 || items.size > FIELDS.size) invalid()
        val kind = decodeKind(items[0])
        return AutomationSchedule(
            kind = kind,
            time = timeDefault(items.getOrNull(1)),
            weekday = optionalU8(items.getOrNull(2)),
            weekdays = optionalWeekdays(items.getOrNull(3)),
            dayOfMonth = optionalU8(items.getOrNull(4)),
            intervalMinutes = optionalU32(items.getOrNull(5)),
            date = nullableString(items.getOrNull(6)),
            timezone = nullableString(items.getOrNull(7)),
        )
    }

    private fun decodeKind(value: JsonValue): AutomationScheduleKind = when (value) {
        is JsonValue.Text -> KINDS[value.value] ?: invalid()

        is JsonValue.Object -> {
            if (value.size != 1) invalid()
            val name = value.keys().single()
            if (value[name] !is JsonValue.Null) invalid()
            KINDS[name] ?: invalid()
        }

        else -> invalid()
    }

    private fun timeDefault(value: JsonValue?): String = when (value) {
        null -> ""
        is JsonValue.Text -> value.value
        else -> invalid()
    }

    private fun nullableString(value: JsonValue?): String? = when (value) {
        null, JsonValue.Null -> null
        is JsonValue.Text -> value.value
        else -> invalid()
    }

    private fun optionalU8(value: JsonValue?): Int? = when (value) {
        null, JsonValue.Null -> null
        is JsonValue.Number -> unsigned(value, U8_MAX)?.toInt() ?: invalid()
        else -> invalid()
    }

    private fun optionalU32(value: JsonValue?): Int? = when (value) {
        null, JsonValue.Null -> null
        is JsonValue.Number -> unsigned(value, U32_MAX)?.toInt() ?: invalid()
        else -> invalid()
    }

    private fun unsigned(value: JsonValue.Number, max: Long): Long? {
        val parsed = value.asLongOrNull() ?: return null
        return if (parsed in 0..max) parsed else null
    }

    private fun optionalWeekdays(value: JsonValue?): List<Int>? = when (value) {
        null, JsonValue.Null -> null

        is JsonValue.Array -> value.values.map { element ->
            val number = element as? JsonValue.Number ?: invalid()
            unsigned(number, U8_MAX)?.toInt() ?: invalid()
        }

        else -> invalid()
    }

    private fun invalid(): Nothing = throw DstuException(
        DstuError.validation("AUTOMATION_SCHEDULE_INVALID", "invalid automation schedule"),
    )
}
