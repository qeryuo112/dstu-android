package com.deepstudent.features.memory.backend

import com.deepstudent.features.memory.api.MemorySearchHit
import com.deepstudent.features.memory.api.MemorySearchPort

/** Applies the caller budget and keeps the retrieval port independent from the search engine. */
class MemorySearchService(private val search: MemorySearchPort) {
    suspend fun retrieve(query: String, limit: Int = DEFAULT_LIMIT): List<MemorySearchHit> {
        require(limit in 1..MAX_LIMIT)
        if (query.isBlank() || query.codePointCount(0, query.length) > MAX_QUERY_CODE_POINTS) return emptyList()
        return search.search(query, limit).take(limit)
    }

    companion object {
        const val DEFAULT_LIMIT = 3
        const val MAX_LIMIT = 10
        const val MAX_QUERY_CODE_POINTS = 512
    }
}
