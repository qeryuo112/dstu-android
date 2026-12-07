package com.deepstudent.features.memory.backend

import com.deepstudent.features.memory.api.MemorySearchHit
import com.deepstudent.features.memory.api.MemorySearchPort
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MemorySearchServiceTest {
    @Test fun oversizedQueryDoesNotReachStorageAndNormalQueriesRespectLimit() {
        runBlocking {
            var calls = 0
            var observedLimit = 0
            val service = MemorySearchService(
                MemorySearchPort { query, limit ->
                    calls++
                    observedLimit = limit
                    listOf(MemorySearchHit("note", "title", query, "2026-12-07"))
                },
            )

            assertEquals(emptyList<MemorySearchHit>(), service.retrieve("界".repeat(513)))
            assertEquals(0, calls)
            assertEquals(listOf("needle"), service.retrieve("needle", 1).map(MemorySearchHit::content))
            assertEquals(1, observedLimit)
            assertThrows(IllegalArgumentException::class.java) { runBlocking { service.retrieve("needle", 0) } }
        }
    }
}
