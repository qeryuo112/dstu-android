package com.deepstudent.services.providers.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.services.providers.api.TokenCount
import com.deepstudent.services.providers.api.TokenCountSource
import com.deepstudent.services.providers.api.TokenEncoding
import com.deepstudent.services.providers.api.TokenizerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * S3.14 cancellation contracts over the real locked vocabulary, complementing
 * S314TokenizerTest (which cancels during vocabulary load and covers vocab
 * corruption and sampling already; none of that is repeated here).
 *
 * 1. The real [TokenizerVocabLoader] loads the locked classpath vocabulary
 *    (the same `/tokenizer/...` resources the loader reads from the APK on
 *    Android) and the locked table is probed with exact small-string ids.
 * 2. A real long-text `count` runs as a child Job and is cooperatively
 *    cancelled only after the actual vocabulary has been acquired: the vocab
 *    injection lambda delegates to the real loader, releases a gate, cancels
 *    the current Job between gate release and return, and then returns the
 *    vocabulary normally. Because the lambda returns normally, the
 *    CancellationException observed by the child can only have been raised by
 *    a cooperative checkpoint inside count() — for this long text the first
 *    such checkpoint is the countWindow() entry ensureActive() on the SAMPLED
 *    path. No mid-BPE-iteration cancellation is claimed: BpeChunker does check
 *    for cancellation every 256 units, but those checkpoints run inside
 *    production code and cannot be latched from a single-threaded test without
 *    touching production code (TokenizerVocab cannot be subclassed or wrapped).
 * 3. The cancelled call must yield no result, must not echo any input text
 *    into the logs, and must leave the same locked vocabulary usable.
 * 4. Non-BMP code points at the 8000/8001 boundary: the PRECISE/SAMPLED
 *    switch counts code points, not UTF-16 units.
 */
class S314TokenizerCancellationTest {

    private fun textField(record: LogRecord, key: String): String = (record.fields[key] as JsonValue.Text).value

    @Test
    fun realLockedVocabLoadsAndYieldsExactSmallStringIds() = runTest {
        val loader = TokenizerVocabLoader()
        val cl100k = loader.load(TokenEncoding.CL100K_BASE)
        val o200k = loader.load(TokenEncoding.O200K_BASE)
        // The second load of the same encoding is the same locked instance.
        assertSame(cl100k, loader.load(TokenEncoding.CL100K_BASE))
        // Internal probes into the real locked table. The ranked merge piece
        // behind `encode("hello world") == [15339, 1917]` is " world" with a
        // leading space; the bare word "world" ranks elsewhere (14957).
        assertEquals(15339, cl100k.id(ByteBuffer.wrap("hello".encodeToByteArray())))
        assertEquals(1917, cl100k.id(ByteBuffer.wrap(" world".encodeToByteArray())))
        assertEquals(14957, cl100k.id(ByteBuffer.wrap("world".encodeToByteArray())))
        assertEquals(100257, cl100k.specials.getValue("<|endoftext|>"))
        assertEquals(199999, o200k.specials.getValue("<|endoftext|>"))
        assertTrue(cl100k.maxPieceLength > 0)
        assertTrue(o200k.maxPieceLength > 0)
        // Exact small strings through a tokenizer fed only by the real loader
        // (ids from the frozen tiktoken@1.0.22 oracle, as in S314TokenizerTest).
        val tokenizer = TiktokenTokenizer { loader.load(it) }
        assertEquals(listOf(15339, 1917), tokenizer.encode("hello world"))
        assertEquals(100257, tokenizer.encode("<|endoftext|>").single())
        assertEquals(listOf(177519, 979, 28428), tokenizer.encode("你好，世界", "gpt-4o"))
        val counted = tokenizer.count("hello world")
        assertEquals(2L, counted.count)
        assertEquals(TokenCountSource.PRECISE, counted.source)
        assertEquals(TokenEncoding.CL100K_BASE, counted.encoding)
    }

    @Test
    fun realLongTextCountIsCooperativelyCancelledAfterVocabAcquisition() = runTest {
        val loader = TokenizerVocabLoader()
        val records = mutableListOf<LogRecord>()
        val logger = object : Logger {
            override fun log(record: LogRecord) {
                records += record
            }
        }
        val gate = CompletableDeferred<Unit>()
        val outcome = CompletableDeferred<TokenCount>()
        val failure = CompletableDeferred<Throwable>()
        var acquired: TokenizerVocab? = null
        var vocabLambdaReturned = false
        val secret = "SECRET-INPUT-CONTENT"
        val longText = secret + "数".repeat(120_000)
        val tokenizer = TiktokenTokenizer(logger) { encoding ->
            val vocabulary = loader.load(encoding)
            acquired = vocabulary
            gate.complete(Unit)
            // The real locked vocabulary has been acquired and handed to
            // count(); cancel the child Job between gate release and return.
            // The lambda itself returns normally, so whatever CancellationException
            // surfaces next was raised by a cooperative checkpoint in the
            // production count() path, not by this lambda. currentCoroutineContext()
            // is the vocabFor call's own context — explicitly the child Job,
            // never the enclosing runTest scope receiver.
            currentCoroutineContext()[Job].let(::checkNotNull).cancel()
            vocabLambdaReturned = true
            vocabulary
        }
        val job = launch {
            try {
                outcome.complete(tokenizer.count(longText))
            } catch (thrown: Throwable) {
                failure.complete(thrown)
                throw thrown
            }
        }
        gate.await()
        // join() only, no external cancel: the sole cancellation request is the
        // one raised inside the vocabFor lambda. If production were not
        // cooperative, a successful count (outcome completed) or a typed
        // failure would be observed distinctly instead of being masked here.
        job.join()

        // No successful result ever leaves the cancelled call.
        assertTrue(job.isCancelled)
        assertFalse(outcome.isCompleted)
        // The child observed exactly one failure, a plain CancellationException
        // (never a typed TokenizerException: cancellation is not a failure),
        // and the vocab lambda had returned the real vocabulary first.
        assertTrue(failure.isCompleted)
        val observed = failure.await()
        assertTrue(observed is CancellationException)
        assertFalse(observed is TokenizerException)
        assertTrue(vocabLambdaReturned)
        // The production measured() wrapper saw the cancellation reach a
        // checkpoint inside count(): exactly one debug record for the count
        // stage with outcome "cancelled".
        assertEquals(1, records.size)
        val record = records.single()
        assertEquals(LogLevel.DEBUG, record.level)
        assertEquals("providers.tokenizer", record.event)
        assertEquals("count", textField(record, "stage"))
        assertEquals("cancelled", textField(record, "outcome"))
        assertEquals(setOf("owner", "stage", "outcome", "duration_ms"), record.fields.keys().toSet())
        // No input text, not even the secret marker, reaches any log record.
        assertFalse(record.toString().contains(secret))
        assertFalse(record.fields.literal().contains(secret))
        // The same locked vocabulary stays usable after the cancelled call.
        val reused = loader.load(TokenEncoding.CL100K_BASE)
        assertSame(acquired, reused)
        assertEquals(15339, reused.id(ByteBuffer.wrap("hello".encodeToByteArray())))
        val recount = TiktokenTokenizer { loader.load(it) }.count("hello world")
        assertEquals(2L, recount.count)
        assertEquals(TokenCountSource.PRECISE, recount.source)
        assertEquals(TokenEncoding.CL100K_BASE, recount.encoding)
    }

    @Test
    fun nonBmpCodepointBoundaryStaysPreciseAt8000AndSamplesAt8001() = runTest {
        val tokenizer = TiktokenTokenizer()
        val at8000 = "😀".repeat(8_000)
        assertEquals(16_000, at8000.length)
        assertEquals(8_000, at8000.codePointCount(0, at8000.length))
        // 16 000 UTF-16 chars at exactly 8 000 non-BMP code points stay PRECISE:
        // the frozen threshold counts code points, not UTF-16 units. The count
        // equals the exact encode of the same text; no per-token oracle value
        // is assumed, only the structural contract.
        val exact = tokenizer.encode(at8000)
        val precise = tokenizer.count(at8000)
        assertEquals(TokenCountSource.PRECISE, precise.source)
        assertEquals(exact.size.toLong(), precise.count)
        assertEquals(TokenEncoding.CL100K_BASE, precise.encoding)
        // One code point past the threshold switches to SAMPLED.
        val above = "😀".repeat(8_001)
        assertEquals(8_001, above.codePointCount(0, above.length))
        val sampled = tokenizer.count(above)
        assertEquals(TokenCountSource.SAMPLED, sampled.source)
        assertEquals(TokenEncoding.CL100K_BASE, sampled.encoding)
        assertTrue(sampled.count > 0)
        // The sampled estimate never under-reports the uniform-text exact count.
        assertTrue(sampled.count >= precise.count)
    }
}
