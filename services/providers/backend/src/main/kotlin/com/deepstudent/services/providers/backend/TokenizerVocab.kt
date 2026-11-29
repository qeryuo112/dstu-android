package com.deepstudent.services.providers.backend

import com.deepstudent.core.common.id.Digests
import com.deepstudent.services.providers.api.TokenEncoding
import com.deepstudent.services.providers.api.TokenizerException
import com.deepstudent.services.providers.api.TokenizerFailureCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.util.Base64
import java.util.regex.Pattern
import kotlin.coroutines.coroutineContext

/** Vocabularies are loaded from locked bytes before making any count available. */
class TokenizerVocab private constructor(
    private val pieces: Map<ByteBuffer, Int>,
    internal val maxPieceLength: Int,
    internal val specials: Map<String, Int>,
    internal val chunkPattern: Pattern,
) {
    internal val specialPattern: Pattern = Pattern.compile(specials.keys.joinToString("|", transform = Pattern::quote))
    internal fun id(piece: ByteBuffer): Int? = pieces[piece]

    companion object {
        internal suspend fun load(encoding: TokenEncoding, ranks: ByteArray, specials: ByteArray, pattern: ByteArray): TokenizerVocab {
            val expected = VocabularyLock.byEncoding.getValue(encoding)
            verify(ranks, expected.ranks)
            verify(specials, expected.specials)
            verify(pattern, expected.pattern)
            val table = readRanks(ranks, expected.count)
            val grammar = pattern.decodeToString().trimEnd('\n')
            return TokenizerVocab(
                table.ids,
                table.maxLength,
                readSpecials(specials),
                compileChunkGrammar(grammar),
            )
        }

        private fun verify(bytes: ByteArray, hash: String) {
            if (Digests.sha256Hex(bytes) != hash) corrupt()
        }

        private suspend fun readRanks(bytes: ByteArray, expected: Int): RankTable {
            val map = HashMap<ByteBuffer, Int>(expected * 4 / 3 + 1)
            val decoder = Base64.getDecoder()
            var maxLength = 0
            var id = 0
            bytes.inputStream().bufferedReader(Charsets.US_ASCII).useLines { lines ->
                for (line in lines) {
                    if (id % 1024 == 0) coroutineContext.ensureActive()
                    val value = decoder.decode(line)
                    if (map.put(ByteBuffer.wrap(value), id++) != null) corrupt()
                    maxLength = maxOf(maxLength, value.size)
                }
            }
            if (id != expected) corrupt()
            return RankTable(map, maxLength)
        }

        private fun readSpecials(bytes: ByteArray): Map<String, Int> = bytes.decodeToString().trimEnd().lineSequence().associate { line ->
            val (text, id) = line.split('\t', limit = 2)
            text to id.toInt()
        }

        private data class RankTable(val ids: Map<ByteBuffer, Int>, val maxLength: Int)
    }
}

class TokenizerVocabLoader(private val readResource: (String) -> ByteArray = ::classpathTokenizerResource) {
    private val cached = mutableMapOf<TokenEncoding, TokenizerVocab>()
    private val lock = Mutex()

    suspend fun load(encoding: TokenEncoding): TokenizerVocab = lock.withLock {
        coroutineContext.ensureActive()
        cached[encoding] ?: read(encoding).also { cached[encoding] = it }
    }

    private suspend fun read(encoding: TokenEncoding): TokenizerVocab = try {
        val name = encoding.wireName
        TokenizerVocab.load(
            encoding,
            readResource("$name.ranks.txt"),
            readResource("$name.specials.txt"),
            readResource("$name.pat.txt"),
        )
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: TokenizerException) {
        throw failure
    } catch (_: Exception) {
        throw TokenizerException(TokenizerFailureCode.VOCAB_UNAVAILABLE)
    }
}

private fun classpathTokenizerResource(name: String): ByteArray =
    checkNotNull(TokenizerVocabLoader::class.java.getResourceAsStream("/tokenizer/$name")).use { it.readBytes() }

// Android's ICU Pattern does not accept UNICODE_CHARACTER_CLASS. Spell out White_Space in both runtimes.
private const val UNICODE_WHITESPACE = "\\x{9}-\\x{d} \\x{85}\\x{a0}\\x{1680}\\x{2000}-\\x{200a}" +
    "\\x{2028}\\x{2029}\\x{202f}\\x{205f}\\x{3000}"

private fun compileChunkGrammar(grammar: String): Pattern = Pattern.compile(
    grammar.replace("\\s", "[$UNICODE_WHITESPACE]").replace("\\S", "[^$UNICODE_WHITESPACE]"),
    Pattern.UNICODE_CASE,
)

private fun corrupt(): Nothing = throw TokenizerException(TokenizerFailureCode.VOCAB_CORRUPT)

private data class VocabularyLock(val count: Int, val ranks: String, val specials: String, val pattern: String) {
    companion object {
        val byEncoding = mapOf(
            TokenEncoding.CL100K_BASE to VocabularyLock(
                100_256,
                "151ca9bce201b7bef3ddc0e68584fd8c0498f68eb3e5bf9f6317cd9a8560e516",
                "0964d6e2288860f0e2321693b3fa5cd7331b2d51dee518efaf9bd2ab3743fa33",
                "d98f9631be1e9607a9848c26c1f9eac1aa9fc21ac6ba82a2fc0741af9780a48f",
            ),
            TokenEncoding.O200K_BASE to VocabularyLock(
                199_998,
                "91325a9272be25c9c91573f37b315f206e63347201895e383cf78ed19d204aea",
                "d07284f94f242d5d74fa7d97311ca3d1618794d7e697bcb93b9d6c7d20efedd9",
                "2d1b8dc11e89af71459b36004f698ab3693f59fd84f63e8ec2b49564ab857420",
            ),
        )
    }
}
