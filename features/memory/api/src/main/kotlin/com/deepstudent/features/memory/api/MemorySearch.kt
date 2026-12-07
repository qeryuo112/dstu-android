package com.deepstudent.features.memory.api

data class MemorySearchHit(val noteId: String, val title: String, val content: String, val updatedAt: String)

/** Stable retrieval contract; storage/search engines may change without changing chat callers. */
fun interface MemorySearchPort {
    suspend fun search(query: String, limit: Int): List<MemorySearchHit>
}
