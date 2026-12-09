package com.deepstudent.app.runtime.terminal

import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class S326ShellLoggingTest {
    @Test fun shellEventsIncludeTrustedIdentityAndOutcomeButExcludePayloads() {
        val execution = message("tools.shell", "SHIZUKU", JsonValue.integer(2000), "execute", "EXIT_NONZERO")
        val refusal = message("tools.scoped.approval", "LINUX", JsonValue.integer(0), "approval", "DENIED")
        val app = message("tools.scoped.approval", "APP", JsonValue.integer(10_326), "approval", "DENIED")
        assertTrue(execution, execution.contains("target=SHIZUKU") && execution.contains("uid=2000"))
        assertTrue(refusal, refusal.contains("target=LINUX") && refusal.contains("uid=0"))
        assertTrue(app, app.contains("target=APP") && app.contains("uid=10326"))
        assertTrue(execution.contains("phase=execute") && execution.contains("result=EXIT_NONZERO"))
        assertTrue(refusal.contains("phase=approval") && refusal.contains("result=DENIED"))
        for (line in listOf(execution, refusal, app)) {
            assertTrue(line.contains("taskId=s326-log-task") && line.contains("duration_ms=4"))
            assertFalse(line.contains("synthetic-private-"))
        }
    }

    @Test fun rejectsTargetOutsideAllowlistAndNonUidValues() {
        val disallowedTarget = message("tools.shell", "ROOT", JsonValue.integer(2000))
        val negative = message("tools.shell", "SHIZUKU", JsonValue.integer(-1))
        val text = message("tools.scoped.approval", "SHIZUKU", JsonValue.text("2000"))
        val fraction = message("tools.shell", "SHIZUKU", JsonValue.Number.raw("2000.5"))
        assertFalse(disallowedTarget.contains("target="))
        for (line in listOf(negative, text, fraction)) assertFalse(line, line.contains("uid="))
    }

    @Test fun otherEventsStillExcludeShellIdentityAndRetainExistingFields() {
        val other = message("tools.dispatch", "SHIZUKU", JsonValue.integer(2000))
        assertFalse(other.contains("target=") || other.contains("uid=") || other.contains("synthetic-private-"))
        assertTrue(other.contains("database=chat_v2") && other.contains("duration_ms=4"))
    }

    private fun message(event: String, target: String, uid: JsonValue, phase: String = "approval", result: String = "DENIED"): String {
        val fields = JsonValue.Object.Builder()
            .put("target", target)
            .put("uid", uid)
            .put("phase", phase)
            .put("result", result)
            .put("duration_ms", 4)
            .put("database", "chat_v2")
            .put("command", "synthetic-private-command")
            .put("reviewText", "synthetic-private-review")
            .put("arguments", "synthetic-private-arguments")
            .put("stdout", "synthetic-private-output")
            .put("stderr", "synthetic-private-errors")
            .build()
        return AndroidOperationLogger.logcatMessage(LogRecord(LogLevel.INFO, event, TaskId.parse("s326-log-task"), fields = fields))
    }
}
