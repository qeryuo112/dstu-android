package com.deepstudent.app.runtime.attachments

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.deepstudent.services.providers.api.TokenCountSource
import com.deepstudent.services.providers.backend.FrozenModelCapabilityDirectory
import com.deepstudent.services.providers.backend.TiktokenTokenizer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class S314TokenizerCandidateAndroidTest {
    @Test
    fun androidLoadsBothLockedVocabulariesAndReplaysSpecials(): Unit = runBlocking {
        val tokenizer = TiktokenTokenizer()
        assertEquals(listOf(100257, 1495, 220, 100258), tokenizer.encode("<|endoftext|> text <|fim_prefix|>"))
        assertEquals(listOf(177519, 979, 28428), tokenizer.encode("你好，世界", "gpt-4o"))
        val whitespace = "a\u0085\u00a0b\u2003\u3000字"
        assertEquals(listOf(64, 126, 227, 4194, 65, 378, 225, 23249, 19113), tokenizer.encode(whitespace))
        assertEquals(listOf(64, 126, 227, 5310, 65, 33203, 1397, 8134), tokenizer.encode(whitespace, "gpt-4o"))
        val count = tokenizer.count("数".repeat(8_001))
        assertEquals(TokenCountSource.SAMPLED, count.source)
        assertEquals(8_801L, count.count)
    }

    @Test
    fun capabilityDirectoryLoadsTheFrozenAsset() {
        val catalog = FrozenModelCapabilityDirectory()
        assertEquals(209, catalog.recordCount)
        assertEquals("2026-10-05", catalog.version)
    }
}
