package com.deepstudent.app.runtime.tools

import android.os.Build
import android.os.Process
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.editor.EditorTestHost
import com.deepstudent.app.execution.requestShizukuForIsolatedApp
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatGenerationModel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal class S326WiredToolDeviceFixture {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val app = (instrumentation.targetContext.applicationContext as DstuApplication).also {
        check(it.packageName == "com.deepstudent.app.s2device") { "isolated test APK required" }
    }
    private val host = EditorTestHost()

    fun start() {
        host.start()
        instrumentation.runOnMainSync { host.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    suspend fun authorizeShizuku(uid: Int): Unit = coroutineScope {
        val grant = if (Build.MODEL == "iPA2475" && uid == 0) {
            val automation = instrumentation.uiAutomation
            val prior = automation.rootInActiveWindow?.windowId
            val name = app.packageManager.getApplicationLabel(app.applicationInfo).toString().withoutSpaces()
            launch {
                while (isActive) {
                    val window = automation.rootInActiveWindow
                    if (window != null && window.windowId != prior && tabletOnce(window, name)) {
                        s326Proof("stage=shizuku-consent scope=once")
                        break
                    }
                    delay(150)
                }
            }
        } else {
            null
        }
        try {
            requestShizukuForIsolatedApp(app)
        } finally {
            grant?.cancelAndJoin()
        }
    }

    fun close() = host.close()

    private fun tabletOnce(root: AccessibilityNodeInfo, label: String): Boolean {
        if (root.packageName?.toString() != SYSTEM_UI) return false
        val prompt = "要允许${label}拥有设备的完全访问权限吗?"
        val names = root.findAccessibilityNodeInfosByText("拥有设备的完全访问权限吗")
        if (names.none { it.isVisibleToUser && it.text?.toString()?.withoutSpaces() == prompt }) return false
        val choice = root.findAccessibilityNodeInfosByText("仅限这一次").singleOrNull {
            it.isVisibleToUser && it.text?.toString()?.withoutSpaces() == "仅限这一次(root)"
        } ?: return false
        var node: AccessibilityNodeInfo? = choice
        repeat(4) {
            val control = node ?: return false
            if (control.packageName?.toString() != SYSTEM_UI) return false
            if (control.isClickable && control.isEnabled) return control.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            node = control.parent
        }
        return false
    }

    private fun String.withoutSpaces() = filterNot(Char::isWhitespace).replace('？', '?').replace('（', '(').replace('）', ')')

    private companion object {
        const val SYSTEM_UI = "com.android.systemui"
    }
}

internal fun s326ToolCall(name: String, key: String, value: String, id: String): List<String> {
    val arguments = JsonValue.obj(key to JsonValue.text(value))
    val call = JsonValue.Object.Builder().put("index", 0).put("id", id).put("type", "function")
        .put("function", JsonValue.Object.Builder().put("name", name).put("arguments", arguments.literal()).build()).build()
    return listOf(
        """{"choices":[{"delta":{"tool_calls":[${call.literal()}]}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        "[DONE]",
    )
}

internal suspend fun MockWebServer.s326Request(model: ChatGenerationModel, toolName: String): JsonValue.Object =
    s318Request(model) { tools ->
        val names = (tools as JsonValue.Array).values.map { ((it as JsonValue.Object)["function"] as JsonValue.Object)["name"] }
        assertTrue("required tool not advertised: $toolName", names.count { it == JsonValue.text(toolName) } == 1)
        assertTrue("Root must not be advertised to chat", names.none { (it as JsonValue.Text).value.contains("root_execute") })
    }

internal fun JsonValue.Object.s326ToolResult(callId: String): JsonValue.Object {
    val messages = (this["messages"] as JsonValue.Array).values
    val tool = messages.last() as JsonValue.Object
    assertEquals(JsonValue.text("tool"), tool["role"])
    assertEquals(JsonValue.text(callId), tool["tool_call_id"])
    return JsonValue.parseObject(tool.s326Text("content"))
}

internal fun JsonValue.Object.s326Text(key: String): String = (this[key] as JsonValue.Text).value

internal fun s326Proof(values: String) {
    android.util.Log.i("DstuS326", "app_uid=${Process.myUid()} $values")
}

internal val s326FinalFrames = listOf(
    """{"choices":[{"delta":{"content":"Verified."}}]}""",
    """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
    "[DONE]",
)
