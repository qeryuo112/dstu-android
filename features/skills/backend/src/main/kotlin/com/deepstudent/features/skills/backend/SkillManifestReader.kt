package com.deepstudent.features.skills.backend

import com.deepstudent.features.skills.api.SkillManifest
import com.deepstudent.features.skills.api.SkillManifestId
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_MANIFEST
import com.deepstudent.features.skills.api.SkillRequirements
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException

private const val MAX_MANIFEST_BYTES = 40_000
private val binary = Regex("[A-Za-z0-9._+-]{1,64}")
private val environment = Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")
private val pythonPackage = Regex("[A-Za-z0-9](?:[A-Za-z0-9._-]{0,62}[A-Za-z0-9])?")
private val dependencyKeys = setOf("bins", "env", "python_packages")

internal class SkillDocument(val manifest: SkillManifest, val body: String?)

internal object SkillManifestReader {
    fun read(input: InputStream, includeBody: Boolean): SkillDocument {
        val text = decode(input)
        val opening = if (text.isNotEmpty() && text[0] == '\uFEFF') 1 else 0
        val openingEnd = lineEnd(text, opening)
        if (openingEnd == text.length || !isDelimiter(text, opening, openingEnd)) invalidManifest()
        val headerStart = openingEnd + 1
        val headerEnd = closingDelimiter(text, headerStart)
        val fields = SkillHeaderSyntax.parse(text.subSequence(headerStart, headerEnd.first).toString())
        val body = if (includeBody) text.subSequence(headerEnd.second, text.length).toString() else null
        return SkillDocument(manifest(fields), body)
    }

    private fun manifest(fields: HeaderMapping): SkillManifest {
        val name = try {
            SkillManifestId(fields.scalar("name") ?: invalidManifest())
        } catch (_: IllegalArgumentException) {
            invalidManifest()
        }
        val description = fields.scalar("description").orEmpty()
        val version = fields.scalar("version")
        if (version != null && version.isBlank()) invalidManifest()
        val main = requirements(fields.mapping("requires"))
        val nested = requirements(fields.mapping("metadata")?.mapping("openclaw")?.mapping("requires"))
        return SkillManifest(name, description, version, merge(main, nested))
    }

    private fun requirements(mapping: HeaderMapping?): SkillRequirements {
        if (mapping != null && !dependencyKeys.containsAll(mapping.keys)) invalidManifest()
        return SkillRequirements(
            mapping?.names("bins", binary).orEmpty(),
            mapping?.names("env", environment).orEmpty(),
            mapping?.names("python_packages", pythonPackage).orEmpty(),
        )
    }

    private fun HeaderMapping.names(key: String, allowed: Regex): List<String> {
        val declaration = this[key] ?: return emptyList()
        if (declaration !is HeaderValue.Items) invalidManifest()
        if (declaration.values.any { !allowed.matches(it) }) invalidManifest()
        return declaration.values
    }

    private fun merge(main: SkillRequirements, nested: SkillRequirements) = SkillRequirements(
        (main.bins + nested.bins).distinct(),
        (main.env + nested.env).distinct(),
        (main.pythonPackages + nested.pythonPackages).distinct(),
    )

    private fun decode(input: InputStream): CharBuffer {
        val raw = ByteArray(MAX_MANIFEST_BYTES + 1)
        var size = 0
        while (size < raw.size) {
            checkSkillCancellation()
            val count = input.read(raw, size, raw.size - size)
            if (count == -1) break
            if (count == 0) invalidManifest()
            size += count
        }
        if (size > MAX_MANIFEST_BYTES) invalidManifest()
        return try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw, 0, size))
        } catch (_: CharacterCodingException) {
            invalidManifest()
        }
    }

    private fun closingDelimiter(text: CharBuffer, start: Int): Pair<Int, Int> {
        var next = start
        while (next < text.length) {
            checkSkillCancellation()
            val end = lineEnd(text, next)
            if (isDelimiter(text, next, end)) return next to minOf(end + 1, text.length)
            next = end + 1
        }
        invalidManifest()
    }

    private fun lineEnd(text: CharBuffer, start: Int): Int {
        var end = start
        while (end < text.length && text[end] != '\n') end++
        return end
    }

    private fun isDelimiter(text: CharBuffer, start: Int, lineEnd: Int): Boolean {
        val end = if (lineEnd in (start + 1) until text.length && text[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
        return end - start == 3 && text[start] == '-' && text[start + 1] == '-' && text[start + 2] == '-'
    }
}

internal fun invalidManifest(): Nothing = throw SkillPackageException(INVALID_MANIFEST)
