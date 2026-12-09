package com.deepstudent.app.runtime.terminal

import com.deepstudent.services.execution.api.ShellCommand
import com.deepstudent.services.execution.api.ShellTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class S326ShellValidationTest {
    @Test
    fun malformedUnicodeCannotBeSilentlyReplacedBeforeExecution() {
        assertThrows(IllegalArgumentException::class.java) { ShellCommand(ShellTarget.LINUX, "printf \uD800") }
    }

    @Test
    fun supplementaryHiddenControlsAreRejectedWithoutRejectingVisibleText() {
        val tag = String(Character.toChars(0xE0001))
        assertThrows(IllegalArgumentException::class.java) { ShellCommand(ShellTarget.SHIZUKU, "printf $tag") }
        assertEquals("printf 测试\n", ShellCommand(ShellTarget.LINUX, "printf 测试\n").text)
    }
}
