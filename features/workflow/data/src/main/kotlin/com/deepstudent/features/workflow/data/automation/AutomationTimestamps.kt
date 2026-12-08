package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

internal object AutomationTimestamps {
    fun format(instant: Instant): String {
        val utc = instant.atOffset(ZoneOffset.UTC)
        val nanos = utc.nano
        val fraction = when {
            nanos == 0 -> ""
            nanos % 1_000_000 == 0 -> "." + (nanos / 1_000_000).toString().padStart(3, '0')
            nanos % 1_000 == 0 -> "." + (nanos / 1_000).toString().padStart(6, '0')
            else -> "." + nanos.toString().padStart(9, '0')
        }
        val date = "%04d-%02d-%02d".format(utc.year, utc.monthValue, utc.dayOfMonth)
        val time = "%02d:%02d:%02d".format(utc.hour, utc.minute, utc.second)
        return "$date" + "T" + time + fraction + "+00:00"
    }

    fun parse(raw: String): Instant = try {
        Instant.parse(raw)
    } catch (failure: RuntimeException) {
        try {
            OffsetDateTime.parse(raw).toInstant()
        } catch (failure: RuntimeException) {
            throw DstuException(DstuError.validation("AUTOMATION_TIMESTAMP_INVALID", "invalid automation timestamp"))
        }
    }
}
