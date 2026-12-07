package com.deepstudent.features.memory.data

import com.deepstudent.features.memory.api.MemorySearchHit
import com.deepstudent.features.memory.api.MemorySearchPort
import com.deepstudent.features.notes.api.MemoryNotes

/** Adapts the VFS notes owner to the stable S3.24 search port. */
class NotesMemorySearchAdapter(private val notes: MemoryNotes) : MemorySearchPort {
    override suspend fun search(query: String, limit: Int): List<MemorySearchHit> {
        if (notes.isMemoryPrivacyMode()) return emptyList()
        return notes.searchMemory(query, limit).map { MemorySearchHit(it.id, it.title, it.content, it.updatedAt) }
    }
}
