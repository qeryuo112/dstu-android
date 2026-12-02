package com.deepstudent.features.skills.backend

import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_MANIFEST
import com.deepstudent.features.skills.api.SkillRequirements
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SkillManifestReaderTest {
    @Test
    fun frozenRequiresMergesBlockAndInlineListsInFirstSeenOrder() {
        // requires-core.ts plus the frozen-agents-requires-oracle.log result.
        val manifest = document(
            """
            name: Fixture
            description: '合成：资料 #1'
            version: "1.2"
            requires:
              bins:
                - node
                - uv
              env: [EXAMPLE_ENV]
              python_packages: [pymupdf]
            metadata:
              openclaw:
                requires: {bins: [uv, 'rg'], env: ['EXAMPLE_ENV'], python_packages: [pymupdf, pillow]}
            """.trimIndent(),
        )
        val result = SkillManifestReader.read(manifest.inputStream(), includeBody = false).manifest
        assertEquals("Fixture", result.name.value)
        assertEquals("合成：资料 #1", result.description)
        assertEquals("1.2", result.version)
        assertEquals(SkillRequirements(listOf("node", "uv", "rg"), listOf("EXAMPLE_ENV"), listOf("pymupdf", "pillow")), result.requires)
    }

    @Test
    fun invalidDependencyDeclarationsCannotTurnIntoEmptyRequirements() {
        val fields = listOf(
            "requires: ['node']",
            "requires: {bins: 'node'}",
            "requires: {bins: [node, ], env: [bad-env]}",
            "requires: {bins: [node], 'bins': [uv]}",
            "requires: {bins: &ref [node]}",
            "requires: {bins: [*ref]}",
            "requires: {bins: [!text node]}",
            "requires: {bins: ['bad bin']}",
            "requires: {env: [9ENV]}",
            "requires: {python_packages: ['../example']}",
            "requires: {unknown_kind: [node]}",
            "metadata:\n  openclaw:\n    requires:\n      env: not_a_list",
        )
        fields.forEach { declaration -> assertInvalid(document("name: Fixture\n$declaration")) }
    }

    @Test
    fun rejectsMissingOrAmbiguousHeaderAndInvalidUtf8EvenAfterTheHeader() {
        listOf(
            "not a header".toByteArray(),
            "---suffix\nname: Fixture\n---\n".toByteArray(),
            "---\nname: Fixture\n---suffix\ntext\n".toByteArray(),
            "---\nname: Fixture\n ---\ntext\n".toByteArray(),
            document("description: no manifest name"),
            document("name: Fixture\n'name': Other"),
            document("name: ${"a".repeat(129)}"),
            document("name: LPT1"),
            document("name: Fixture\nversion: [one, two]"),
            document("name: Fixture") + byteArrayOf(0xc3.toByte(), 0x28),
            document("name: Fixture\ndescription: ") + byteArrayOf(0xff.toByte()),
        ).forEach(::assertInvalid)
    }

    @Test
    fun bodyIsOnlyTheExactStrictlyDecodedContentAfterFrontmatter() {
        val manifest = "---\r\nname: Fixture\r\n---\r\n\r\n正文 🧪\r\n---\r\n".toByteArray()
        assertEquals("\r\n正文 🧪\r\n---\r\n", SkillManifestReader.read(manifest.inputStream(), includeBody = true).body)
    }

    private fun document(header: String): ByteArray = "---\n$header\n---\n# fixture body\n".toByteArray()

    private fun assertInvalid(bytes: ByteArray) {
        val failure = assertThrows(SkillPackageException::class.java) {
            SkillManifestReader.read(bytes.inputStream(), includeBody = false)
        }
        assertEquals(INVALID_MANIFEST, failure.problem)
    }
}
