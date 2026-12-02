package com.deepstudent.features.environments.data

import com.deepstudent.features.environments.api.EnvironmentCommandException
import com.deepstudent.features.environments.api.EnvironmentFailureCode
import com.deepstudent.features.environments.api.InstalledVersion
import com.deepstudent.features.environments.api.PackageReceipt
import com.deepstudent.features.environments.backend.EnvironmentCheckpoint
import com.deepstudent.features.environments.backend.EnvironmentJournal
import com.deepstudent.features.environments.backend.EnvironmentJournalIdentity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant

class EnvironmentInstalledReceiptsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun missingBaseIsNotCreated() {
        val base = temporary.root.resolve("missing-environments")
        assertTrue(readInstalledEnvironmentReceipts(base).isEmpty())
        assertFalse(base.exists())
    }

    @Test fun historicalReceiptsWithoutAnActiveGenerationAreNotInstalled() {
        val base = temporary.root.resolve("environments")
        val file = EnvironmentPaths(base).journal
        FileEnvironmentJournalStore(file).save(journal(activeGeneration = null))
        val bytes = file.readBytes()
        assertEquals(emptyList<PackageReceipt>(), readInstalledEnvironmentReceipts(base))
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun existingActiveReceiptsAreReadWithoutChangingJournalBytes() {
        val base = temporary.root.resolve("environments")
        val file = EnvironmentPaths(base).journal
        FileEnvironmentJournalStore(file).save(journal(activeGeneration = "generation-test"))
        val bytes = file.readBytes()
        assertEquals(listOf(git), readInstalledEnvironmentReceipts(base))
        assertArrayEquals(bytes, file.readBytes())
        assertFalse(base.resolve("runtime").exists())
    }

    @Test fun corruptJournalIsNotTreatedAsMissing() {
        val base = temporary.root.resolve("environments")
        val file = EnvironmentPaths(base).journal
        check(checkNotNull(file.parentFile).mkdirs())
        file.writeText("not an environment journal")
        val bytes = file.readBytes()
        val rejected = assertThrows(EnvironmentCommandException::class.java) { readInstalledEnvironmentReceipts(base) }
        assertEquals(EnvironmentFailureCode.CORRUPT_STATE, rejected.failure.code)
        assertArrayEquals(bytes, file.readBytes())
        assertFalse(base.resolve("runtime").exists())
    }

    private val at = Instant.parse("2026-01-01T00:00:00Z")
    private val git = PackageReceipt("git", at.toString(), listOf(InstalledVersion("git", "2.43.0", "apt")))

    private fun journal(activeGeneration: String?) = EnvironmentJournal(
        identity = EnvironmentJournalIdentity("rootfs-test", "a".repeat(64), "generation-test"),
        checkpoint = if (activeGeneration == null) EnvironmentCheckpoint.VERIFY else EnvironmentCheckpoint.DONE,
        activeGeneration = activeGeneration,
        receipts = mapOf(git.recipeId to git),
        updatedAt = at,
    )
}
