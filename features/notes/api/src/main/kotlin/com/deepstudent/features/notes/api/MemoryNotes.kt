package com.deepstudent.features.notes.api

/** Memory is stored in notes within the configured memory-root tree. */
data class MemoryNote(val id: String, val title: String, val content: String, val tags: List<String>, val updatedAt: String)

data class WriteMemory(val idempotencyKey: String, val title: String, val content: String, val tags: List<String> = emptyList())

/** Narrow memory operations implemented by the VFS notes owner. */
interface MemoryNotes {
    suspend fun searchMemory(query: String, topK: Int = 5): List<MemoryNote>
    suspend fun readMemory(noteId: String): MemoryNote?
    suspend fun writeMemory(command: WriteMemory): MemoryNote

    /** Append an extracted activity to the local daily log, or accept an already recorded entry. */
    suspend fun appendMemoryActivity(idempotencyKey: String, entry: String)
    suspend fun isMemoryPrivacyMode(): Boolean
    suspend fun setMemoryPrivacyMode(enabled: Boolean)
    suspend fun isMemoryAutoExtractEnabled(): Boolean
    suspend fun setMemoryAutoExtractEnabled(enabled: Boolean)
}
