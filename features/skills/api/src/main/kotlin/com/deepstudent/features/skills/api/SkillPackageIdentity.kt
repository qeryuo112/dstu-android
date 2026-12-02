package com.deepstudent.features.skills.api

private val logicalId = Regex("[A-Za-z0-9_-]{1,128}")
private val digest = Regex("[a-f0-9]{64}")
private val numberedDevice = Regex("(?:COM|LPT)[1-9¹²³]")
private val devices = setOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$")
private val excludedDirectories = setOf("node_modules", ".git", "target", "dist", "build")

@JvmInline
value class SkillInstallationId(val value: String) {
    init {
        require(logicalId.matches(value)) { "Invalid logical skill installation ID" }
    }
}

@JvmInline
value class SkillManifestId(val value: String) {
    init {
        require(logicalId.matches(value) && portableSegment(value)) { "Invalid skill manifest ID" }
    }
}

@JvmInline
value class SkillPackageSha256(val value: String) {
    init {
        require(digest.matches(value)) { "Invalid skill package digest" }
    }
}

@JvmInline
value class SkillPackagePath(val value: String) {
    init {
        require(portablePath(value)) { "Invalid portable skill package path" }
    }
}

/** Selection of one inspected local installation; this value alone cannot authenticate a package. */
data class SkillPackageKey(val installationId: SkillInstallationId, val manifestId: SkillManifestId, val packageSha256: SkillPackageSha256)

private fun portablePath(path: String): Boolean {
    if (path.length !in 1..1024 || path.toByteArray().size > 1024) return false
    if (!Charsets.UTF_8.newEncoder().canEncode(path)) return false
    return path.split('/').all { portableSegment(it) && it.lowercase() !in excludedDirectories }
}

private fun portableSegment(segment: String): Boolean {
    if (segment.isEmpty() || segment.toByteArray().size > 255) return false
    if (segment.last() in " ." || segment.any(::illegalPathChar)) return false
    val stem = segment.substringBefore('.').trimEnd(' ').uppercase()
    return stem !in devices && !numberedDevice.matches(stem)
}

private fun illegalPathChar(char: Char): Boolean = char.code in 0..31 || char.code in 127..159 || char in "\\<>:\"|?*"
