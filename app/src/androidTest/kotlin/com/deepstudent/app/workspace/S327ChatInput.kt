package com.deepstudent.app.workspace

import android.util.Log
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.editor.EditorTestHost
import kotlin.math.abs

internal class S327ChatInput(private val compose: ComposeTestRule, private val host: EditorTestHost) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    fun awaitExpandedModelSettings(timeoutMillis: Long) {
        var recent: Observation? = null
        try {
            compose.waitUntil(timeoutMillis) {
                val current = observe("chat-target-0", null)
                recent = current
                current.targetCount > 0 && current.settingsExpanded
            }
        } catch (failure: Throwable) {
            val current = runCatching { observe("chat-target-0", null) }.getOrNull() ?: recent
            val toggleTextCounts = listOf("展开模型设置", "收起模型设置").associateWith { text ->
                compose.onAllNodesWithText(text).fetchSemanticsNodes().size
            }
            val presentTags = modelSettingTags.filter { tag ->
                compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
            }
            val message = "S327Input tag=chat-target-0 phase=settings_expanded timeout=${timeoutMillis}ms " +
                "recent=$current toggleTextCounts=$toggleTextCounts presentTags=$presentTags"
            Log.e(TAG, message)
            throw AssertionError(message).also { it.initCause(failure) }
        }
        log("chat-target-0", "settings_expanded", checkNotNull(recent))
    }

    fun replaceTextAfterScroll(tag: String, value: String) {
        val modelInput = tag in modelInputTags
        var phase = "scroll_to_field"
        var bodyFailure: Throwable? = null
        try {
            compose.onNodeWithTag(tag).performScrollTo()
            phase = "field_ready_before_ime"
            await(tag, phase, value) { current ->
                current.fieldCount == 1 && current.fieldDisplayed && current.fieldEnabled && current.settingsExpanded
            }

            phase = "tap_field"
            compose.onNodeWithTag(tag).performClick()
            phase = "ime_focus_and_composer"
            await(tag, phase, value) { current ->
                current.imeVisible && current.fieldCount == 1 && current.fieldFocused && current.fieldEnabled &&
                    current.settingsExpanded && current.composerMatch && (!modelInput || current.fieldFullyVisible)
            }
            phase = "layout_stable_with_ime"
            val settled = awaitStableLayout(
                tag,
                phase,
                value,
                requireVisibleField = false,
                requireFullyVisibleField = modelInput,
            )
            if (!modelInput && (!settled.fieldDisplayed || !settled.fieldUnoccluded)) {
                compose.onNodeWithTag(tag).performScrollTo()
                phase = "field_visible_after_scroll"
                awaitStableLayout(tag, phase, value, requireVisibleField = true)
            }

            phase = "replace_text"
            compose.onNodeWithTag(tag).performTextReplacement(value)
            phase = "replacement_readback"
            await(tag, phase, value) { current ->
                current.valueMatches == true && (
                    !modelInput || (
                        current.imeVisible && current.fieldFocused && current.fieldEnabled && current.settingsExpanded &&
                            current.composerMatch && current.fieldFullyVisible
                        )
                    )
            }
        } catch (failure: Throwable) {
            if (failure.message?.startsWith(TAG) != true) {
                val recent = runCatching { observe(tag, value) }.getOrNull()
                val message = "S327Input tag=$tag phase=$phase failed recent=$recent"
                Log.e(TAG, message)
                failure.addSuppressed(AssertionError(message))
            }
            bodyFailure = failure
            throw failure
        } finally {
            try {
                hideIme()
                val hidden = await(tag, "ime_hidden", value) { !it.imeVisible }
                if (bodyFailure == null) {
                    await(tag, "settings_value_and_composer_restored", value) { current ->
                        !current.imeVisible && current.settingsExpanded && current.fieldCount == 1 &&
                            current.valueMatches == true && current.composerMatch &&
                            current.inputAvailable && current.sendAvailable
                    }
                } else {
                    log(tag, "after_ime_hidden", hidden)
                }
            } catch (cleanupFailure: Throwable) {
                val originalFailure = bodyFailure
                if (originalFailure == null) throw cleanupFailure
                originalFailure.addSuppressed(cleanupFailure)
            }
        }
    }

    private fun awaitStableLayout(
        tag: String,
        phase: String,
        value: String,
        requireVisibleField: Boolean,
        requireFullyVisibleField: Boolean = false,
    ): Observation {
        var previous: Observation? = null
        return await(tag, phase, value) { current ->
            val ready = current.imeVisible && current.fieldCount == 1 && current.fieldFocused &&
                current.fieldEnabled && current.settingsExpanded && current.composerMatch
            val visible = (!requireVisibleField || (current.fieldDisplayed && current.fieldUnoccluded)) &&
                (!requireFullyVisibleField || current.fieldFullyVisible)
            if (!ready || !visible) {
                previous = null
                false
            } else {
                val stable = current == previous
                previous = current
                stable
            }
        }
    }

    private fun await(tag: String, phase: String, value: String?, condition: (Observation) -> Boolean): Observation {
        var recent: Observation? = null
        try {
            compose.waitUntil(TIMEOUT_MILLIS) {
                val current = observe(tag, value)
                recent = current
                condition(current)
            }
        } catch (failure: Throwable) {
            val current = runCatching { observe(tag, value) }.getOrNull() ?: recent
            val message = "S327Input tag=$tag phase=$phase timeout=${TIMEOUT_MILLIS}ms recent=$current"
            Log.e(TAG, message)
            throw AssertionError(message).also { it.initCause(failure) }
        }
        return checkNotNull(recent).also { log(tag, phase, it) }
    }

    private fun observe(tag: String, expectedValue: String?): Observation {
        val fields = compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
        val field = fields.singleOrNull()
        val window = windowObservation()
        val bounds = field?.boundsInWindow
        val fieldSize = field?.size
        val fieldPosition = field?.positionInWindow
        val fieldVisibleHeight = bounds?.height
        val fieldFullHeight = fieldSize?.height
        val fieldUnoccluded = bounds?.let {
            maxOf(it.left, 0f) < minOf(it.right, window.width.toFloat()) &&
                maxOf(it.top, 0f) < minOf(it.bottom, window.visibleBottom.toFloat())
        } ?: false
        val prompt = compose.onAllNodesWithTag("chat-prompt").fetchSemanticsNodes().singleOrNull()
        val messageTop = prompt?.boundsInWindow?.top
        val fieldMustClearMessageBar = tag in modelInputTags
        val fieldFullyVisible = if (field != null && bounds != null && fieldSize != null && fieldPosition != null) {
            val fullBounds = Rect(
                fieldPosition.x,
                fieldPosition.y,
                fieldPosition.x + fieldSize.width,
                fieldPosition.y + fieldSize.height,
            )
            withinOnePixel(bounds.left, fullBounds.left) && withinOnePixel(bounds.top, fullBounds.top) &&
                withinOnePixel(bounds.right, fullBounds.right) && withinOnePixel(bounds.bottom, fullBounds.bottom) &&
                withinOnePixel(bounds.width, fieldSize.width.toFloat()) &&
                withinOnePixel(bounds.height, fieldSize.height.toFloat()) &&
                fullBounds.left >= -1f && fullBounds.top >= -1f &&
                fullBounds.right <= window.width + 1f && fullBounds.bottom <= window.visibleBottom + 1f &&
                (!fieldMustClearMessageBar || messageTop?.let { fullBounds.bottom <= it + 1f } == true)
        } else {
            false
        }
        val textMatches = expectedValue?.let { expected ->
            field?.let { node -> runCatching { node.config[SemanticsProperties.EditableText].text == expected }.getOrDefault(false) }
                ?: false
        }
        val composerNodes = compose.onAllNodesWithTag("chat-composer").fetchSemanticsNodes()
        val conversationNodes = compose.onAllNodesWithTag("chat-conversation").fetchSemanticsNodes()
        val promptCount = nodeCount("chat-prompt")
        val sendCount = nodeCount("chat-send")

        return Observation(
            fieldCount = fields.size,
            fieldFocused = field?.let { node ->
                runCatching { node.config[SemanticsProperties.Focused] }.getOrDefault(false)
            } ?: false,
            fieldDisplayed = fields.size == 1 && displayed(tag),
            fieldEnabled = fields.size == 1 && enabled(tag),
            fieldBounds = bounds,
            fieldVisibleHeight = fieldVisibleHeight,
            fieldFullHeight = fieldFullHeight,
            fieldUnoccluded = fieldUnoccluded,
            fieldFullyVisible = fieldFullyVisible,
            messageTop = messageTop,
            settingsExpandedCount = expandedSettingsCount(),
            targetCount = nodeCount("chat-target-0"),
            imeVisible = window.imeVisible,
            imeBottom = window.imeBottom,
            decorHeight = window.height,
            visibleBottom = window.visibleBottom,
            conversationHeight = conversationNodes.singleOrNull()?.boundsInWindow?.height,
            composerCount = composerNodes.size,
            composerHeight = composerNodes.singleOrNull()?.boundsInWindow?.height,
            inputAvailable = promptCount == 1 && available("chat-prompt"),
            sendAvailable = sendCount == 1 && available("chat-send"),
            valueMatches = textMatches,
        )
    }

    private fun windowObservation(): WindowObservation {
        var observation: WindowObservation? = null
        instrumentation.runOnMainSync {
            val decor = host.activity.window.decorView
            val insets = ViewCompat.getRootWindowInsets(decor)
            val imeVisible = insets?.isVisible(WindowInsetsCompat.Type.ime()) == true
            val imeBottom = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
            val height = decor.height
            observation = WindowObservation(
                width = decor.width,
                height = height,
                imeVisible = imeVisible,
                imeBottom = imeBottom,
                visibleBottom = height - if (imeVisible) imeBottom else 0,
            )
        }
        return checkNotNull(observation)
    }

    private fun hideIme() {
        if (windowObservation().imeVisible) {
            instrumentation.runOnMainSync {
                WindowCompat.getInsetsController(host.activity.window, host.activity.window.decorView)
                    .hide(WindowInsetsCompat.Type.ime())
            }
        }
    }

    private fun expandedSettingsCount(): Int = compose.onAllNodesWithText("收起模型设置").fetchSemanticsNodes().size

    private fun nodeCount(tag: String): Int = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size

    private fun displayed(tag: String): Boolean = runCatching { compose.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess

    private fun enabled(tag: String): Boolean = runCatching { compose.onNodeWithTag(tag).assertIsEnabled() }.isSuccess

    private fun available(tag: String): Boolean = displayed(tag) && enabled(tag)

    private fun withinOnePixel(value: Float, expected: Float): Boolean = abs(value - expected) <= 1f

    private fun log(tag: String, phase: String, observation: Observation) {
        Log.i(
            TAG,
            "tag=$tag phase=$phase fields=${observation.fieldCount} focused=${observation.fieldFocused} " +
                "visible=${observation.fieldDisplayed} fieldHeight=${observation.fieldVisibleHeight}/${observation.fieldFullHeight} " +
                "fullyVisible=${observation.fieldFullyVisible} unobscured=${observation.fieldUnoccluded} " +
                "enabled=${observation.fieldEnabled} settings=${observation.settingsExpanded} " +
                "ime=${observation.imeVisible} imeBottom=${observation.imeBottom}/${observation.decorHeight} " +
                "visibleBottom=${observation.visibleBottom} messageTop=${observation.messageTop} " +
                "chatHeight=${observation.conversationHeight} " +
                "composerHeight=${observation.composerHeight} composerReady=${observation.composerMatch} " +
                "matches={value:${observation.valueMatches ?: "n/a"},input:${observation.inputAvailable},send:${observation.sendAvailable}}",
        )
    }

    private data class Observation(
        val fieldCount: Int,
        val fieldFocused: Boolean,
        val fieldDisplayed: Boolean,
        val fieldEnabled: Boolean,
        val fieldBounds: Rect?,
        val fieldVisibleHeight: Float?,
        val fieldFullHeight: Int?,
        val fieldUnoccluded: Boolean,
        val fieldFullyVisible: Boolean,
        val messageTop: Float?,
        val settingsExpandedCount: Int,
        val targetCount: Int,
        val imeVisible: Boolean,
        val imeBottom: Int,
        val decorHeight: Int,
        val visibleBottom: Int,
        val conversationHeight: Float?,
        val composerCount: Int,
        val composerHeight: Float?,
        val inputAvailable: Boolean,
        val sendAvailable: Boolean,
        val valueMatches: Boolean?,
    ) {
        val settingsExpanded: Boolean get() = settingsExpandedCount == 1
        val composerMatch: Boolean get() = composerCount == 1 && (composerHeight ?: 0f) > 0f
    }

    private data class WindowObservation(
        val width: Int,
        val height: Int,
        val imeVisible: Boolean,
        val imeBottom: Int,
        val visibleBottom: Int,
    )

    private companion object {
        const val TAG = "S327Input"
        const val TIMEOUT_MILLIS = 15_000L
        val modelInputTags = setOf(
            "chat-target-0-base-url",
            "chat-target-0-model",
            "chat-target-0-window",
        )
        val modelSettingTags = listOf(
            "chat-target-0",
            "chat-target-0-base-url",
            "chat-target-0-provider",
            "chat-target-0-protocol",
            "chat-target-0-auth",
            "chat-target-0-credential",
            "chat-target-0-model",
            "chat-target-0-window",
            "chat-target-0-images",
            "chat-target-0-audio",
            "chat-target-0-tools",
            "chat-target-0-thinking-DEFAULT",
            "chat-target-0-thinking-ENABLED",
            "chat-target-0-thinking-DISABLED",
        )
    }
}
