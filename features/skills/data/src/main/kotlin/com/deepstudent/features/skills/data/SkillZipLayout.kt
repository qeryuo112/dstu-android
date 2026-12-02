package com.deepstudent.features.skills.data

import com.deepstudent.features.skills.api.SkillPackagePath
import com.deepstudent.services.backup.api.ArchiveCatalog
import com.deepstudent.services.backup.api.ArchiveEntry
import com.deepstudent.services.backup.api.ArchiveEntryKind.DIRECTORY
import com.deepstudent.services.backup.api.ArchiveEntryKind.FILE

private const val MAX_ZIP_ENTRIES = 2000
private const val MAX_NAME_BYTES = 1024
private val contentDirectories = setOf("scripts", "references", "assets", "agents", "templates", "examples")
private val rootFiles = setOf("skill.md", "_meta.json", "skill-card.md", "readme", "license")

internal class SkillZipMember(val archivePath: String, val path: String, val size: Long) {
    val pathBytes = path.toByteArray()
}

internal object SkillZipLayout {
    fun inspect(catalog: ArchiveCatalog): List<SkillZipMember> {
        if (catalog.entries.size !in 1..MAX_ZIP_ENTRIES) invalidArchive()
        val entries = catalog.entries.map(::entry).sortedBy { it.foldedSortKey }
        for (index in 1 until entries.size) validateNeighbours(entries[index - 1], entries[index])
        val manifest = entries.singleOrNull { it.isManifest() } ?: invalidArchive()
        val prefix = manifest.path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        return members(entries, prefix)
    }

    private fun entry(entry: ArchiveEntry): PortableEntry {
        checkArchiveCancellation()
        val directory = when (entry.kind) {
            DIRECTORY -> true
            FILE -> false
            else -> invalidArchive()
        }
        val size = entry.size ?: invalidArchive()
        if (size !in 0L..MAX_SKILL_FILE_BYTES || (directory && size != 0L)) invalidArchive()
        return PortableEntry(portableName(entry.path, directory).value, entry.path, directory, size)
    }

    private fun portableName(raw: String, directory: Boolean): SkillPackagePath {
        if (raw.length > MAX_NAME_BYTES || raw.toByteArray().size > MAX_NAME_BYTES) invalidArchive()
        return SkillPackagePath(if (directory) raw.removeSuffix("/") else raw)
    }

    private fun members(entries: List<PortableEntry>, prefix: String): List<SkillZipMember> {
        var total = 0L
        return entries.mapNotNull { entry ->
            checkArchiveCancellation()
            if (entry.directory && prefix.startsWith("${entry.path}/")) return@mapNotNull null
            if (!entry.path.startsWith(prefix)) invalidArchive()
            val digitized = entry.path.removePrefix(prefix)
            if (!supported(digitized.lowercase(), entry.directory)) invalidArchive()
            if (entry.directory) return@mapNotNull null
            total += entry.size
            if (total > MAX_SKILL_ZIP_BYTES) invalidArchive()
            val path = if (entry.isManifest()) SKILL_MANIFEST_PATH else digitized
            SkillZipMember(entry.archivePath, path, entry.size)
        }
    }

    private fun supported(path: String, directory: Boolean): Boolean {
        val top = path.substringBefore('/')
        if (directory || top != path) return top in contentDirectories
        return path in rootFiles || path.startsWith("readme.") || path.startsWith("license.")
    }

    // Segment boundaries sort before the other path characters, so each folded subtree is contiguous.
    private fun validateNeighbours(left: PortableEntry, right: PortableEntry) {
        checkArchiveCancellation()
        var index = 0
        while (true) {
            val leftEnd = segmentEnd(left.path, index)
            val rightEnd = segmentEnd(right.path, index)
            val a = left.path.substring(index, leftEnd)
            val b = right.path.substring(index, rightEnd)
            if (a != b) {
                if (a.lowercase() == b.lowercase()) invalidArchive()
                return
            }
            val lastLeft = leftEnd == left.path.length
            val lastRight = rightEnd == right.path.length
            if (lastLeft || lastRight) {
                validateAncestor(left, right, lastLeft, lastRight)
                return
            }
            index = leftEnd + 1
        }
    }

    private fun validateAncestor(left: PortableEntry, right: PortableEntry, lastLeft: Boolean, lastRight: Boolean) {
        if (lastLeft && lastRight) invalidArchive()
        if (!(if (lastLeft) left else right).directory) invalidArchive()
    }

    private fun segmentEnd(path: String, start: Int): Int = path.indexOf('/', start).let { if (it < 0) path.length else it }

    private class PortableEntry(val path: String, val archivePath: String, val directory: Boolean, val size: Long) {
        val foldedSortKey: String = path.lowercase().replace('/', '\u0000')
        fun isManifest(): Boolean = !directory && path.substringAfterLast('/').lowercase() == "skill.md"
    }
}
