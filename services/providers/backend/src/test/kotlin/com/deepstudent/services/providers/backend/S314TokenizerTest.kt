package com.deepstudent.services.providers.backend

import com.deepstudent.services.providers.api.TokenCountSource
import com.deepstudent.services.providers.api.TokenEncoding
import com.deepstudent.services.providers.api.TokenizerException
import com.deepstudent.services.providers.api.TokenizerFailureCode
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File

/**
 * S3.14 candidate tests. All counts and ids were produced by the real
 * tiktoken@1.0.22 in the frozen desktop tree via tools/tokenizer/
 * s3-14-oracle.mjs and the frozen vitest suite; this suite asserts the Kotlin
 * port reproduces them (multilingual, emoji, specials, boundaries) plus the
 * sampling, cancellation, log-safety and vocabulary-integrity contracts.
 */
class S314TokenizerTest {

    private fun resourceBytes(name: String): ByteArray = File("src/main/resources/tokenizer/$name").readBytes()

    private fun newTokenizer(): TiktokenTokenizer = TiktokenTokenizer()

    @Test
    fun `pickEncoding matches the frozen model families`() {
        val tokenizer = newTokenizer()
        val o200k =
            listOf("gpt-4o", "gpt-4o-mini", "gpt-4.1", "gpt-4.5-preview", "gpt-5", "o1-preview", "o3-mini", "o4-mini", "openai/o200k")
        for (hint in o200k) {
            assertThat(tokenizer.pickEncoding(hint)).isEqualTo(TokenEncoding.O200K_BASE)
        }
        for (hint in listOf("gpt-4-turbo", "gpt-3.5-turbo", "claude-3-7-sonnet", "proto1-model", "xo1")) {
            assertThat(tokenizer.pickEncoding(hint)).isEqualTo(TokenEncoding.CL100K_BASE)
        }
        assertThat(tokenizer.pickEncoding(null)).isEqualTo(TokenEncoding.CL100K_BASE)
        // o-series prefix requires an ASCII word boundary before it.
        assertThat(tokenizer.pickEncoding("xo1")).isEqualTo(TokenEncoding.CL100K_BASE)
    }

    @Test
    fun `short text exact ids match real tiktoken`() = runTest {
        val tokenizer = newTokenizer()
        assertThat(tokenizer.encode("hello world")).containsExactly(15339, 1917).inOrder()
        assertThat(tokenizer.encode("")).isEmpty()
        assertThat(tokenizer.encode("hello world 你好，世界")).hasSize(9)
        assertThat(tokenizer.encode("<|endoftext|>")).containsExactly(100257)
        assertThat(tokenizer.encode("你好，世界", "gpt-4o")).hasSize(3)
    }

    @Test
    fun `counts are PRECISE at or below 8000 and SAMPLED above`() = runTest {
        val tokenizer = newTokenizer()
        val short = tokenizer.count("hello world")
        assertThat(short.source).isEqualTo(TokenCountSource.PRECISE)
        assertThat(short.encoding).isEqualTo(TokenEncoding.CL100K_BASE)
        assertThat(short.count).isEqualTo(2)

        val prose = "The quick brown fox jumps over the lazy dog. "
        val at8000 = prose.repeat(400).take(8000)
        val exact8000 = tokenizer.encode(at8000).size
        val count8000 = tokenizer.count(at8000)
        assertThat(count8000.source).isEqualTo(TokenCountSource.PRECISE)
        assertThat(count8000.count).isEqualTo(exact8000.toLong())

        val above = prose.repeat(400).take(8001)
        val sampled = tokenizer.count(above)
        assertThat(sampled.source).isEqualTo(TokenCountSource.SAMPLED)
        assertThat(sampled.count).isGreaterThan(0)
        // Sampled density never under-reports the exact head window.
        assertThat(sampled.count).isAtLeast(exact8000.toLong())
    }

    @Test
    fun `f32 heuristic matches the frozen vectors`() = runTest {
        val tokenizer = newTokenizer()
        assertThat(tokenizer.estimateHeuristic("").count).isEqualTo(0)
        assertThat(tokenizer.estimateHeuristic("hello world").count).isEqualTo(3)
        assertThat(tokenizer.estimateHeuristic("你好，世界").count).isEqualTo(5)
        assertThat(tokenizer.estimateHeuristic("!!!...").count).isEqualTo(2)
        assertThat(tokenizer.estimateHeuristic("カタカナ").count).isEqualTo(4)
        assertThat(tokenizer.estimateHeuristic("한글").count).isEqualTo(2)
        assertThat(tokenizer.estimateHeuristic("😀").count).isEqualTo(1)
        assertThat(tokenizer.estimateHeuristic(".".repeat(100_000)).count).isEqualTo(30_028)
        assertThat(tokenizer.estimateHeuristic(" ".repeat(100_000)).count).isEqualTo(4_999)
        assertThat(tokenizer.estimateHeuristic("😀".repeat(100_000)).count).isEqualTo(79_988)
        assertThat(tokenizer.estimateHeuristic("AA").count).isEqualTo(1)
        assertThat(tokenizer.estimateHeuristic("\t\n\u000C\r ".repeat(6)).count).isEqualTo(1)
        // Native core.ts flavor: ASCII whitespace 0x09..0x0d INCLUDES vertical
        // tab, so \v accumulates 0.05 (frozen native vector: \v x10 = 1).
        assertThat(tokenizer.estimateHeuristic("\u000B".repeat(10)).count).isEqualTo(1)
    }

    @Test
    fun `pipeline heuristic flavor excludes vertical tab from whitespace`() {
        // host/plugins/llm/src/tokens.ts isAsciiWhitespace omits \v; frozen
        // pipeline vector: \v x10 = 3 while native = 1.
        assertThat(PipelineHeuristicEstimate.estimate("\u000B".repeat(10))).isEqualTo(3)
        assertThat(PipelineHeuristicEstimate.estimate("hello world")).isEqualTo(3)
        assertThat(PipelineHeuristicEstimate.estimate(".".repeat(100_000))).isEqualTo(30_028)
        assertThat(PipelineHeuristicEstimate.estimate("\t\n\u000C\r ".repeat(6))).isEqualTo(1)
    }

    @Test
    fun `multilingual emoji and special corpora match the oracle`() = runTest {
        val tokenizer = newTokenizer()
        // (text, model hint or null, expected ids) — values from the real
        // tiktoken@1.0.22 (see PROVENANCE + oracle tool).
        val cases = listOf(
            Triple("hello world", null as String?, listOf(15339, 1917)),
            Triple("你好，世界", "gpt-4o", listOf(177519, 979, 28428)),
            Triple("<|endoftext|> text <|fim_prefix|> more <|endofprompt|>", null, listOf(100257, 1495, 220, 100258, 810, 220, 100276)),
            Triple("<|endoftext|> text <|endofprompt|> tail", "gpt-4o", listOf(199999, 2201, 220, 200018, 12742)),
            Triple("a<|endoftext|>b", null, listOf(64, 100257, 65)),
            Triple("<|endoftext|><|endoftext|>", null, listOf(100257, 100257)),
            Triple("user says <|endoftext|> literally", null, listOf(882, 2795, 220, 100257, 16280)),
            Triple("1234567890", null, listOf(4513, 10961, 16474, 15)),
        )
        for ((text, hint, expected) in cases) {
            assertThat(tokenizer.encode(text, hint)).isEqualTo(expected)
        }
    }

    @Test
    fun `corpus fixtures from the oracle replay exactly`() = runTest {
        val fixtures = File("src/test/resources/s314-oracle-fixtures.json").readText()
        val tokenizer = newTokenizer()
        val root = com.deepstudent.core.common.json.JsonParser.parse(fixtures)
        val cases = (root as com.deepstudent.core.common.json.JsonValue.Object)["cases"]!!
            as com.deepstudent.core.common.json.JsonValue.Object
        for (name in cases.keys()) {
            val case = cases[name]!! as com.deepstudent.core.common.json.JsonValue.Object
            val text = ((case["text"]!!) as com.deepstudent.core.common.json.JsonValue.Text).value
            val cl = (case["cl100k"]!! as com.deepstudent.core.common.json.JsonValue.Array).values
                .map { ((it as com.deepstudent.core.common.json.JsonValue.Number).asLongOrNull()!!).toInt() }
            val o2 = (case["o200k"]!! as com.deepstudent.core.common.json.JsonValue.Array).values
                .map { ((it as com.deepstudent.core.common.json.JsonValue.Number).asLongOrNull()!!).toInt() }
            assertThat(tokenizer.encode(text)).isEqualTo(cl)
            assertThat(tokenizer.encode(text, "gpt-4o")).isEqualTo(o2)
        }
    }

    @Test
    fun `sampled long text stays fast and never under-reports density`() = runTest {
        val tokenizer = newTokenizer()
        // 200k CJK chars: densest segment density is 1.0 token/char, margin 1.1.
        val pathological = "数".repeat(200_000)
        val started = System.nanoTime()
        val estimate = tokenizer.count(pathological)
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000
        assertThat(elapsedMillis).isLessThan(5_000)
        assertThat(estimate.count).isAtLeast(100_000)
        assertThat(estimate.count).isAtMost(400_000)
        assertThat(estimate.source).isEqualTo(TokenCountSource.SAMPLED)
    }

    @Test
    fun `cancelled vocabulary load returns no partial count`() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val tokenizer = TiktokenTokenizer {
            gate.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
        val job = launch { tokenizer.count("数".repeat(120_000)) }
        gate.await()
        job.cancelAndJoin()
        assertThat(job.isCancelled).isTrue()
    }

    @Test
    fun `vocabulary integrity failures are typed`() = runTest {
        val ranks = resourceBytes("cl100k_base.ranks.txt")
        // Truncated rows must fail with VOCAB_CORRUPT, not miscount.
        val truncated = java.util.Arrays.copyOf(ranks, ranks.size - 64)
        try {
            TokenizerVocab.load(
                TokenEncoding.CL100K_BASE,
                truncated,
                resourceBytes("cl100k_base.specials.txt"),
                resourceBytes("cl100k_base.pat.txt"),
            )
            org.junit.Assert.fail("expected VOCAB_CORRUPT")
        } catch (failure: TokenizerException) {
            assertThat(failure.code).isEqualTo(TokenizerFailureCode.VOCAB_CORRUPT)
        }
        // Row count mismatch (o200k rows under the cl100k expectation).
        val o200kRows = resourceBytes("o200k_base.ranks.txt")
        try {
            TokenizerVocab.load(
                TokenEncoding.CL100K_BASE,
                o200kRows,
                resourceBytes("cl100k_base.specials.txt"),
                resourceBytes("cl100k_base.pat.txt"),
            )
            org.junit.Assert.fail("expected VOCAB_CORRUPT")
        } catch (failure: TokenizerException) {
            assertThat(failure.code).isEqualTo(TokenizerFailureCode.VOCAB_CORRUPT)
        }
    }

    @Test
    fun `exceptions and results never echo input text`() = runTest {
        val tokenizer = newTokenizer()
        val secret = "SECRET-INPUT-CONTENT"
        val count = tokenizer.count(secret)
        assertThat(count.toString()).doesNotContain(secret)
        val failure = TokenizerException(TokenizerFailureCode.TEXT_TOO_LARGE)
        assertThat(failure.message).doesNotContain(secret)
        assertThat(failure.toString()).doesNotContain(secret)
    }

    @Test
    fun `boundary counts at 8000 and 8001 follow the frozen oracle`() = runTest {
        val tokenizer = newTokenizer()
        val fixtures = File("src/test/resources/s314-oracle-fixtures.json").readText()
        val root = com.deepstudent.core.common.json.JsonParser.parse(fixtures)
        val cases = (root as com.deepstudent.core.common.json.JsonValue.Object)["cases"]!!
            as com.deepstudent.core.common.json.JsonValue.Object
        for (name in listOf("boundary_7999", "boundary_8000", "boundary_8001")) {
            val case = cases[name]!! as com.deepstudent.core.common.json.JsonValue.Object
            val text = ((case["text"]!!) as com.deepstudent.core.common.json.JsonValue.Text).value
            val expected = (case["cl100k"]!! as com.deepstudent.core.common.json.JsonValue.Array).values.size
            val counted = tokenizer.count(text)
            if (name == "boundary_8001") {
                assertThat(counted.source).isEqualTo(TokenCountSource.SAMPLED)
            } else {
                assertThat(counted.source).isEqualTo(TokenCountSource.PRECISE)
                assertThat(counted.count).isEqualTo(expected.toLong())
            }
        }
    }
}
