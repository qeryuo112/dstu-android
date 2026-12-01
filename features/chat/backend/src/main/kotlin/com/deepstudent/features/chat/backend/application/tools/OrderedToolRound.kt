package com.deepstudent.features.chat.backend.application.tools

import com.deepstudent.features.chat.backend.application.AssistantBlockLimits
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.min

enum class ToolRoundAccess { PARALLEL_READ, SERIAL_READ, SERIAL_WRITE }

internal class ToolRoundWork<T>(val access: ToolRoundAccess, val resourceKey: String?, val run: suspend () -> T)

/**
 * Runs one assistant tool round: consecutive [ToolRoundAccess.PARALLEL_READ] declarations share a
 * bounded window, every other declaration waits for the whole open segment and runs alone.
 *
 * The window mirrors frozen `StreamExt::buffered`: the first `min(width, size)` items start, and a
 * slot is only released when the head of the queue has finished, so a later item finishing early
 * keeps occupying its slot. Results are published in declaration order. An unexpected failure or a
 * parent cancellation cancels the segment, awaits every started sibling, and stops later segments.
 * The caller's job is also checked when an item is entered, when it leaves, and before the batch
 * is handed back, so a cancellation raised by any item — including one that never suspends and
 * holds no contended lock — stops the remaining items and never publishes a partial result.
 *
 * The round has no user identity or authorization of its own: the host only hands it calls already
 * narrowed by the dispatch preparation step. [ToolRoundWork.resourceKey] is a host-validated
 * canonical logical resource, never an arbitrary OS path, and writes must carry one.
 */
internal class OrderedToolRound(parallelism: Int = DEFAULT_PARALLELISM) {
    private val width = parallelism.also {
        require(it in 1..MAX_PARALLELISM) { "invalid tool round parallelism" }
    }
    private val maxCalls = AssistantBlockLimits().maxTools
    private val locks = ToolRoundResourceLocks()

    suspend fun <T> run(work: List<ToolRoundWork<T>>): List<T> {
        require(work.size <= maxCalls) { "tool round exceeds declaration limit" }
        require(work.none { it.access == ToolRoundAccess.SERIAL_WRITE && it.resourceKey == null }) {
            "serial write requires a resource key"
        }
        if (work.isEmpty()) return emptyList()
        val results = ArrayList<T>(work.size)
        var index = 0
        while (index < work.size) {
            currentCoroutineContext().ensureActive()
            val head = work[index]
            if (head.access == ToolRoundAccess.PARALLEL_READ) {
                val end = parallelSegmentEnd(work, index)
                results += runWindow(work.subList(index, end))
                index = end
            } else {
                results += runSerial(head)
                index++
            }
            currentCoroutineContext().ensureActive()
        }
        currentCoroutineContext().ensureActive()
        return results
    }

    private fun <T> parallelSegmentEnd(work: List<ToolRoundWork<T>>, start: Int): Int {
        var end = start + 1
        while (end < work.size && work[end].access == ToolRoundAccess.PARALLEL_READ) end++
        return end
    }

    private suspend fun <T> runSerial(item: ToolRoundWork<T>): List<T> {
        val key = item.resourceKey
        val result = when (item.access) {
            ToolRoundAccess.SERIAL_WRITE -> locks.write(requireNotNull(key)) { item.run() }
            else -> if (key == null) item.run() else locks.read(key) { item.run() }
        }
        return listOf(result)
    }

    private suspend fun <T> runWindow(items: List<ToolRoundWork<T>>): List<T> = coroutineScope {
        val window = ArrayDeque<Deferred<T>>()
        var next = 0
        fun startNext() {
            if (next >= items.size) return
            val item = items[next++]
            window.addLast(async { locks.read(item.resourceKey) { item.run() } })
        }
        while (window.size < min(width, items.size)) startNext()
        val results = ArrayList<T>(items.size)
        repeat(items.size) {
            results += window.removeFirst().await()
            startNext()
        }
        results
    }

    private companion object {
        const val DEFAULT_PARALLELISM = 4
        const val MAX_PARALLELISM = 4
    }
}
