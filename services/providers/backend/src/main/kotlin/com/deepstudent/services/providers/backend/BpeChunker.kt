package com.deepstudent.services.providers.backend

import com.deepstudent.services.providers.api.TokenizerException
import com.deepstudent.services.providers.api.TokenizerFailureCode
import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer
import java.util.PriorityQueue
import kotlin.coroutines.coroutineContext

/** Byte-pair merging, ordered by lowest rank then the original left byte position. */
internal class BpeChunker(private val bytes: ByteArray, private val vocab: TokenizerVocab) {
    private val next = IntArray(bytes.size) { it + 1 }
    private val previous = IntArray(bytes.size + 1) { it - 1 }
    private val active = BooleanArray(bytes.size) { true }
    private val pending = PriorityQueue(compareBy<Merge>({ it.rank }, { it.start }))

    suspend fun appendTo(output: MutableList<Int>) {
        vocab.id(ByteBuffer.wrap(bytes))?.let {
            output.add(it)
            return
        }
        val context = coroutineContext
        for (start in 0 until bytes.lastIndex) {
            if (start % CHECKPOINT == 0) context.ensureActive()
            offer(start)
        }
        var merges = 0
        while (pending.isNotEmpty()) {
            if (merges++ % CHECKPOINT == 0) context.ensureActive()
            merge(pending.remove())
        }
        var start = 0
        while (start < bytes.size) {
            if (start % CHECKPOINT == 0) context.ensureActive()
            val end = next[start]
            output += rank(start, end) ?: throw TokenizerException(TokenizerFailureCode.VOCAB_CORRUPT)
            start = end
        }
    }

    private fun rank(start: Int, end: Int): Int? =
        if (end - start > vocab.maxPieceLength) null else vocab.id(ByteBuffer.wrap(bytes, start, end - start))

    private fun offer(start: Int) {
        if (start < 0) return
        val middle = next[start]
        if (middle >= bytes.size) return
        val end = next[middle]
        rank(start, end)?.let { pending.add(Merge(start, middle, end, it)) }
    }

    private fun merge(pair: Merge) {
        if (!active[pair.start] || next[pair.start] != pair.middle || next[pair.middle] != pair.end) return
        active[pair.middle] = false
        next[pair.start] = pair.end
        previous[pair.end] = pair.start
        offer(previous[pair.start])
        offer(pair.start)
    }

    private data class Merge(val start: Int, val middle: Int, val end: Int, val rank: Int)
    private companion object {
        const val CHECKPOINT = 256
    }
}
