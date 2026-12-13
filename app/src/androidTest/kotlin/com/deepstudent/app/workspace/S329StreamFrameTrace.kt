package com.deepstudent.app.workspace

import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.ViewTreeObserver
import android.view.Window
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.features.chat.ui.ChatBlockKind
import com.deepstudent.features.chat.ui.ChatWorkspaceController
import com.deepstudent.features.chat.ui.ChatWorkspaceState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

internal data class S329UpdateFrame(
    val prefixIndex: Int,
    val stateObservedMonotonicNs: Long,
    val assistantMessageCount: Int,
    val assistantBodyBlockCount: Int,
    val drawMonotonicNs: Long,
    val frameId: Long,
    val frameStartMonotonicNs: Long,
    val frameTimestampSource: String,
    val uiSemanticsVerifiedMonotonicNs: Long,
    val frameTotalDurationNs: Long,
    val frameDroppedReports: Int,
    val intervalFrameCount: Int,
    val intervalTotalFrameDurationNs: Long,
    val droppedFrameCount: Int,
    val intervalDroppedFrameReports: Int,
)

internal data class S329FrameSample(val updates: List<S329UpdateFrame>, val refreshRateHz: Double, val sendStartedMonotonicNs: Long)

internal class S329StreamFrameTrace(private val activity: android.app.Activity, private val controller: ChatWorkspaceController) :
    AutoCloseable {
    private val lock = Any()
    private val thread = HandlerThread("s329-frame-metrics").apply { start() }
    private val handler = Handler(thread.looper)
    private val window = activity.window
    private val decor = window.decorView
    private var active = false
    private var sessionId: String? = null
    private var sendStartedNs: Long? = null
    private var lastObservedPrefix = 0
    private var nextFrameId = 0L
    private var failure: CompletableDeferred<String>? = null
    private var stateSignals = emptyList<CompletableDeferred<StateObservation>>()
    private var presentationSignals = emptyList<CompletableDeferred<S329UpdateFrame>>()
    private var confirmedSignals = emptyList<CompletableDeferred<Unit>>()
    private var uiVerificationTimesNs = LongArray(3)
    private var states = emptyList<StateObservation?>()
    private var draws = emptyList<MutableList<DrawObservation>>()
    private var frames = mutableListOf<MetricFrame>()
    private var selected = emptyList<MatchedFrame?>()
    private val usedFrameIds = mutableSetOf<Long>()
    private val prefixes = listOf("星", "星河", "星河河")
    private val refreshRateHz = decor.display?.refreshRate?.toDouble() ?: Double.NaN
    private val refreshIntervalNs = (1_000_000_000.0 / refreshRateHz).toLong()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val frameListener = Window.OnFrameMetricsAvailableListener { _, metrics, droppedReports ->
        val frame = MetricFrame(
            id = synchronized(lock) { ++nextFrameId },
            timestampNs = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP).takeIf { it > 0L }
                ?: metrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP),
            timestampSource = if (metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) > 0L) "intended_vsync" else "vsync",
            totalDurationNs = metrics.getMetric(FrameMetrics.TOTAL_DURATION),
            droppedReports = droppedReports.coerceAtLeast(0),
        )
        synchronized(lock) {
            if (active) {
                frames.add(frame)
                resolveMatchesLocked()
            }
        }
    }

    private val drawListener = ViewTreeObserver.OnDrawListener {
        val state = controller.state.value
        val drawnAt = System.nanoTime()
        synchronized(lock) {
            if (active && state.conversation.sessionId == sessionId) {
                val ordinal = prefixOrdinal(state) ?: return@OnDrawListener
                val index = ordinal - 1
                if (states[index] != null && draws[index].size < MAX_DRAWS_PER_PREFIX) {
                    draws[index].add(DrawObservation(drawnAt))
                    resolveMatchesLocked()
                }
            }
        }
    }

    init {
        check(refreshRateHz.isFinite() && refreshRateHz > 0.0) { "S329_FRAME_REFRESH_RATE_UNAVAILABLE" }
        check(refreshIntervalNs > 0L) { "S329_FRAME_INTERVAL_UNAVAILABLE" }
        instrumentation.runOnMainSync {
            window.addOnFrameMetricsAvailableListener(frameListener, handler)
            decor.viewTreeObserver.addOnDrawListener(drawListener)
        }
    }

    fun beginSample(index: Int, currentSessionId: String) {
        drainMetrics()
        synchronized(lock) {
            check(!active) { "S329_FRAME_SAMPLE_ALREADY_ACTIVE" }
            active = true
            sessionId = currentSessionId
            sendStartedNs = null
            lastObservedPrefix = 0
            failure = CompletableDeferred()
            stateSignals = List(3) { CompletableDeferred() }
            presentationSignals = List(3) { CompletableDeferred() }
            confirmedSignals = List(3) { CompletableDeferred() }
            uiVerificationTimesNs = LongArray(3)
            states = List(3) { null }
            draws = List(3) { mutableListOf() }
            frames = mutableListOf()
            selected = List(3) { null }
            usedFrameIds.clear()
        }
    }

    fun markSendStarted(monotonicNs: Long) {
        synchronized(lock) {
            check(active && sendStartedNs == null) { "S329_SEND_CLOCK_STATE_INVALID" }
            sendStartedNs = monotonicNs
        }
    }

    fun sendStartedMonotonicNs(): Long = synchronized(lock) {
        checkNotNull(sendStartedNs) { "S329_SEND_CLOCK_MISSING" }
    }

    fun observeState(state: ChatWorkspaceState) {
        val observedAt = System.nanoTime()
        synchronized(lock) {
            if (!active || state.conversation.sessionId != sessionId) return
            val assistantMessages = state.conversation.messages.filter { it.role == "assistant" }
            if (assistantMessages.isEmpty()) return
            if (assistantMessages.size != 1) return failLocked("S329_ASSISTANT_MESSAGE_COUNT_INVALID")
            val assistant = assistantMessages.single()
            val bodies = assistant.blocks.filter { it.kind == ChatBlockKind.CONTENT }
            if (bodies.isEmpty()) return
            if (bodies.size != 1) return failLocked("S329_ASSISTANT_BODY_BLOCK_COUNT_INVALID")
            val text = bodies.single().text?.takeIf(String::isNotEmpty) ?: return
            val ordinal = prefixes.indexOf(text) + 1
            if (ordinal <= 0) return failLocked("S329_ASSISTANT_PREFIX_UNEXPECTED")
            if (ordinal <= lastObservedPrefix) {
                if (ordinal == lastObservedPrefix) return
                return failLocked("S329_ASSISTANT_PREFIX_REWOUND")
            }
            if (ordinal != lastObservedPrefix + 1) return failLocked("S329_ASSISTANT_PREFIX_ORDER_INVALID")
            val observation = StateObservation(ordinal, observedAt, assistantMessages.size, bodies.size)
            states = states.toMutableList().also { it[ordinal - 1] = observation }
            lastObservedPrefix = ordinal
            stateSignals[ordinal - 1].complete(observation)
            resolveMatchesLocked()
        }
    }

    fun stateSignalReady(prefixIndex: Int): Boolean = stateSignals[prefixIndex - 1].isCompleted

    fun presentationSignalReady(prefixIndex: Int): Boolean = presentationSignals[prefixIndex - 1].isCompleted

    fun failureReady(): Boolean = failure?.isCompleted == true

    suspend fun awaitPresented(prefixIndex: Int): S329UpdateFrame = withTimeout(SIGNAL_AWAIT_TIMEOUT_MS) {
        select {
            presentationSignals[prefixIndex - 1].onAwait { it }
            checkNotNull(failure).onAwait { throw IllegalStateException(it) }
        }
    }

    suspend fun awaitState(prefixIndex: Int): Long = withTimeout(SIGNAL_AWAIT_TIMEOUT_MS) {
        select {
            stateSignals[prefixIndex - 1].onAwait { it.observedAtNs }
            checkNotNull(failure).onAwait { throw IllegalStateException(it) }
        }
    }

    suspend fun awaitConfirmedPresented(prefixIndex: Int) = withTimeout(SIGNAL_AWAIT_TIMEOUT_MS) {
        select<Unit> {
            confirmedSignals[prefixIndex - 1].onAwait { }
            checkNotNull(failure).onAwait { throw IllegalStateException(it) }
        }
    }

    fun confirmPresented(prefixIndex: Int, verifiedAtNs: Long) {
        synchronized(lock) {
            val index = prefixIndex - 1
            val matched = checkNotNull(selected[index]) { "S329_FRAME_NOT_MATCHED_$prefixIndex" }
            check(verifiedAtNs >= matched.draw.drawAtNs) { "S329_UI_CONFIRMATION_CLOCK_INVALID" }
            check(uiVerificationTimesNs[index] == 0L) { "S329_UI_CONFIRMED_TWICE_$prefixIndex" }
            uiVerificationTimesNs[index] = verifiedAtNs
            confirmedSignals[index].complete(Unit)
        }
    }

    fun finishSample(): S329FrameSample {
        drainMetrics()
        return synchronized(lock) {
            check(active) { "S329_FRAME_SAMPLE_NOT_ACTIVE" }
            active = false
            val started = checkNotNull(sendStartedNs) { "S329_SEND_CLOCK_MISSING" }
            val selectedFrames = selected.mapIndexed { index, match ->
                val item = checkNotNull(match) { "S329_FRAME_MATCH_MISSING_${index + 1}" }
                val boundaryStart = if (index == 0) started else checkNotNull(selected[index - 1]).frame.timestampNs
                val interval = frames.filter { it.timestampNs > boundaryStart && it.timestampNs <= item.frame.timestampNs }
                check(interval.any { it.id == item.frame.id }) { "S329_FRAME_INTERVAL_EMPTY_${index + 1}" }
                val dropped = interval.sumOf { missedVsyncs(it.totalDurationNs) }
                S329UpdateFrame(
                    prefixIndex = item.state.prefixIndex,
                    stateObservedMonotonicNs = item.state.observedAtNs,
                    assistantMessageCount = item.state.assistantMessageCount,
                    assistantBodyBlockCount = item.state.assistantBodyBlockCount,
                    drawMonotonicNs = item.draw.drawAtNs,
                    frameId = item.frame.id,
                    frameStartMonotonicNs = item.frame.timestampNs,
                    frameTimestampSource = item.frame.timestampSource,
                    uiSemanticsVerifiedMonotonicNs = checkNotNull(uiVerificationTimesNs[index].takeIf { it > 0L }) {
                        "S329_UI_CONFIRMATION_MISSING_${index + 1}"
                    },
                    frameTotalDurationNs = item.frame.totalDurationNs,
                    frameDroppedReports = item.frame.droppedReports,
                    intervalFrameCount = interval.size,
                    intervalTotalFrameDurationNs = interval.sumOf(MetricFrame::totalDurationNs),
                    droppedFrameCount = dropped,
                    intervalDroppedFrameReports = interval.sumOf(MetricFrame::droppedReports),
                )
            }
            check(selectedFrames.map(S329UpdateFrame::frameId).toSet().size == 3) { "S329_FRAME_REUSED" }
            S329FrameSample(selectedFrames, refreshRateHz, started)
        }
    }

    private fun resolveMatchesLocked() {
        for (index in 0 until 3) {
            if (selected[index] != null) continue
            val state = states[index] ?: return
            val match = draws[index].asSequence()
                .filter { it.drawAtNs >= state.observedAtNs }
                .mapNotNull { draw ->
                    val frame = frames.asSequence()
                        .filter { candidate ->
                            candidate.id !in usedFrameIds && candidate.timestampNs > 0L && candidate.totalDurationNs > 0L &&
                                candidate.timestampNs <= draw.drawAtNs && candidate.frameEndNs >= draw.drawAtNs
                        }
                        .maxByOrNull(MetricFrame::timestampNs)
                    frame?.let { MatchedFrame(state, draw, it) }
                }
                .firstOrNull()
                ?: return
            usedFrameIds.add(match.frame.id)
            selected = selected.toMutableList().also { it[index] = match }
            presentationSignals[index].complete(
                S329UpdateFrame(
                    prefixIndex = match.state.prefixIndex,
                    stateObservedMonotonicNs = match.state.observedAtNs,
                    assistantMessageCount = match.state.assistantMessageCount,
                    assistantBodyBlockCount = match.state.assistantBodyBlockCount,
                    drawMonotonicNs = match.draw.drawAtNs,
                    frameId = match.frame.id,
                    frameStartMonotonicNs = match.frame.timestampNs,
                    frameTimestampSource = match.frame.timestampSource,
                    uiSemanticsVerifiedMonotonicNs = 0L,
                    frameTotalDurationNs = match.frame.totalDurationNs,
                    frameDroppedReports = match.frame.droppedReports,
                    intervalFrameCount = 0,
                    intervalTotalFrameDurationNs = 0L,
                    droppedFrameCount = 0,
                    intervalDroppedFrameReports = 0,
                ),
            )
        }
    }

    private fun prefixOrdinal(state: ChatWorkspaceState): Int? {
        val assistant = state.conversation.messages.singleOrNull { it.role == "assistant" } ?: return null
        val body = assistant.blocks.singleOrNull { it.kind == ChatBlockKind.CONTENT }?.text ?: return null
        return (prefixes.indexOf(body) + 1).takeIf { it > 0 }
    }

    private fun failLocked(message: String) {
        val line = Throwable().stackTrace.drop(1).firstOrNull { it.fileName == "S329StreamFrameTrace.kt" }?.lineNumber ?: 288
        failure?.complete("$message|S329StreamFrameTrace.kt:$line")
    }

    private fun missedVsyncs(durationNs: Long): Int = (ceil(durationNs.toDouble() / refreshIntervalNs).toInt() - 1).coerceAtLeast(0)

    private fun drainMetrics() {
        val latch = CountDownLatch(1)
        check(handler.post { latch.countDown() } && latch.await(5, TimeUnit.SECONDS)) { "S329_FRAME_METRICS_HANDLER_STALLED" }
    }

    override fun close() {
        synchronized(lock) {
            active = false
            failure?.complete("S329_FRAME_TRACE_CLOSED")
        }
        instrumentation.runOnMainSync {
            window.removeOnFrameMetricsAvailableListener(frameListener)
            val observer = decor.viewTreeObserver
            if (observer.isAlive) observer.removeOnDrawListener(drawListener)
        }
        thread.quitSafely()
        thread.join(5_000)
        check(!thread.isAlive) { "S329_FRAME_METRICS_THREAD_STALLED" }
    }

    private data class StateObservation(
        val prefixIndex: Int,
        val observedAtNs: Long,
        val assistantMessageCount: Int,
        val assistantBodyBlockCount: Int,
    )

    private data class DrawObservation(val drawAtNs: Long)

    private data class MetricFrame(
        val id: Long,
        val timestampNs: Long,
        val timestampSource: String,
        val totalDurationNs: Long,
        val droppedReports: Int,
    ) {
        val frameEndNs: Long get() = timestampNs + totalDurationNs
    }

    private data class MatchedFrame(val state: StateObservation, val draw: DrawObservation, val frame: MetricFrame)

    private companion object {
        const val MAX_DRAWS_PER_PREFIX = 256
        const val SIGNAL_AWAIT_TIMEOUT_MS = 1_000L
    }
}
