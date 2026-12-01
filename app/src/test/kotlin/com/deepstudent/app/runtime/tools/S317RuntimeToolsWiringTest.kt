package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.MainRuntimeResources
import org.junit.Assert.assertTrue
import org.junit.Test

class S317RuntimeToolsWiringTest {
    @Test
    fun runtimeResourcesExposeProcessToolOwner() {
        assertTrue(
            "MainRuntimeResources must expose getTools() returning MainRuntimeTools",
            MainRuntimeResources::class.java.declaredMethods.any {
                it.name == "getTools" && it.parameterCount == 0 && it.returnType.simpleName == "MainRuntimeTools"
            },
        )
    }
}
