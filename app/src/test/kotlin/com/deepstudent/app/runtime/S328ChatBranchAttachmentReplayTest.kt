package com.deepstudent.app.runtime

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatMessageTarget
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.MessagePayload
import com.deepstudent.features.chat.api.SessionDetails
import com.deepstudent.features.chat.data.ChatBranchAssetCopies
import com.deepstudent.features.chat.data.ChatBranchAssetCopy
import com.deepstudent.features.chat.data.SqlChatConversationMutations
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.resources.api.ChatAttachmentId
import com.deepstudent.services.resources.api.ChatAttachmentPath
import com.deepstudent.services.resources.data.assets.ChatAttachmentAssetStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.time.Instant

class S328ChatBranchAttachmentReplayTest {
    private val root = Files.createTempDirectory("s328-branch-asset").toFile()
    private val activeRoot = Files.createTempDirectory(root.toPath(), "active-").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val source = "sess_s328_branch_asset"
    private val bytes = "s328-independent-branch-file".toByteArray()
    private val hash = Digests.sha256Hex(bytes)
    private val sourceId = "att_s328_branch"
    private val sourcePath = ChatAttachmentPath.build(ChatAttachmentId.parse(sourceId), hash)
    private val now = Instant.parse("2026-12-13T00:00:00Z")
    private val assets = ChatAttachmentAssetStore(activeRoot)

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun branchCopiesFileToNewCanonicalOwnerAndSurvivesDatabaseReopen() = runBlocking {
        val branch = open().use { db ->
            seed(db)
            assets.install(sourcePath, bytes, 1024)
            val commands = commands(db, MainChatBranchAssetCopies(activeRoot))
            val view = checkNotNull(commands.snapshot(source))
            commands.branch(ChatMessageTarget(source, "msg_user", view.revision))
        }
        val copiedId = branch.ids.attachments.getValue(sourceId)
        val copiedMessageId = branch.ids.messages.getValue("msg_user")
        val copiedPath = ChatAttachmentPath.build(ChatAttachmentId.parse(copiedId), hash)

        open().use { db ->
            val copied = checkNotNull(SqlChatRepository(db).load(branch.sessionId))
            val message = copied.messages.single()
            val reference = ((message.payload.attachments as JsonValue.Array).values.single() as JsonValue.Object)
            val rowPath = db.query("SELECT storage_path FROM chat_v2_attachments WHERE id='$copiedId' AND message_id='$copiedMessageId'") {
                it.text(0)
            }.single()
            assertEquals(copiedId, (reference["id"] as JsonValue.Text).value)
            assertEquals(copiedPath.value, (reference["storagePath"] as JsonValue.Text).value)
            assertEquals(copiedPath.value, rowPath)
            assertEquals(
                sourcePath.value,
                db.query("SELECT storage_path FROM chat_v2_attachments WHERE id='$sourceId'") {
                    it.text(0)
                }.single(),
            )
            assertEquals(listOf(source), db.query("SELECT id FROM chat_v2_sessions WHERE id='$source'") { it.text(0) })
        }
        assertArrayEquals(bytes, assets.read(sourcePath, bytes.size.toLong(), 1024))
        assertArrayEquals(bytes, assets.read(copiedPath, bytes.size.toLong(), 1024))
        assertFalse(
            Files.isSameFile(
                activeRoot.toPath().resolve("chat_attachments/${sourcePath.attachmentId.value}/${sourcePath.sha256}"),
                activeRoot.toPath().resolve("chat_attachments/${copiedPath.attachmentId.value}/${copiedPath.sha256}"),
            ),
        )
    }

    @Test fun failedSourceVerificationDoesNotCreateBranchOrChangeTheOriginalFile() = runBlocking {
        open().use { db ->
            seed(db)
            assets.install(sourcePath, bytes, 1024)
            val damaged = bytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            activeRoot.toPath().resolve(
                "chat_attachments/${sourcePath.attachmentId.value}/${sourcePath.sha256}",
            ).toFile().writeBytes(damaged)
            val commands = commands(db, MainChatBranchAssetCopies(activeRoot))
            val target = commands.snapshot(source)!!.let { ChatMessageTarget(source, "msg_user", it.revision) }

            assertThrows(IllegalStateException::class.java) { runBlocking { commands.branch(target) } }

            assertEquals(listOf(source), db.query("SELECT id FROM chat_v2_sessions") { it.text(0) })
            assertEquals(1L, db.query("SELECT count(*) FROM chat_v2_attachments") { it.long(0) }.single())
            assertArrayEquals(
                damaged,
                activeRoot.toPath().resolve("chat_attachments/${sourcePath.attachmentId.value}/${sourcePath.sha256}").toFile().readBytes(),
            )
            assertEquals(1L, Files.list(activeRoot.toPath().resolve("chat_attachments")).use { it.count() })
        }
    }

    @Test fun cancellationAfterAssetPreparationRemovesTheNewFileBeforeReturning() = runBlocking {
        open().use { db ->
            seed(db)
            assets.install(sourcePath, bytes, 1024)
            val delegate = MainChatBranchAssetCopies(activeRoot)
            var prepared: ChatBranchAssetCopy? = null
            val copies = object : ChatBranchAssetCopies {
                override suspend fun copy(value: ChatBranchAssetCopy): Boolean {
                    prepared = value
                    val created = delegate.copy(value)
                    currentCoroutineContext().cancel()
                    return created
                }

                override suspend fun remove(value: ChatBranchAssetCopy) = delegate.remove(value)
            }
            val commands = commands(db, copies)
            val target = commands.snapshot(source)!!.let { ChatMessageTarget(source, "msg_user", it.revision) }
            val branch = async { commands.branch(target) }

            val failure = runCatching { branch.await() }.exceptionOrNull()

            assertTrue(failure is CancellationException)
            assertEquals(listOf(source), db.query("SELECT id FROM chat_v2_sessions") { it.text(0) })
            assertEquals(1L, db.query("SELECT count(*) FROM chat_v2_attachments") { it.long(0) }.single())
            val request = checkNotNull(prepared)
            val destination = ChatAttachmentPath.parse(request.targetPath)
            assertFalse(Files.exists(activeRoot.toPath().resolve("chat_attachments/${destination.attachmentId.value}"), NOFOLLOW_LINKS))
            assertArrayEquals(bytes, assets.read(sourcePath, bytes.size.toLong(), 1024))
        }
    }

    @Test fun concurrentHistoryChangeAfterCopyRollsBackBranchAndRemovesTheNewFile() = runBlocking {
        open().use { db ->
            seed(db)
            assets.install(sourcePath, bytes, 1024)
            val delegate = MainChatBranchAssetCopies(activeRoot)
            var prepared: ChatBranchAssetCopy? = null
            val copies = object : ChatBranchAssetCopies {
                override suspend fun copy(value: ChatBranchAssetCopy): Boolean {
                    prepared = value
                    val created = delegate.copy(value)
                    db.execute("UPDATE chat_v2_blocks SET content='changed during copy' WHERE id='blk_user'")
                    return created
                }

                override suspend fun remove(value: ChatBranchAssetCopy) = delegate.remove(value)
            }
            val commands = commands(db, copies)
            val target = commands.snapshot(source)!!.let { ChatMessageTarget(source, "msg_user", it.revision) }

            val failure = assertThrows(DstuException::class.java) { runBlocking { commands.branch(target) } }

            assertEquals("CHAT_HISTORY_CONFLICT", failure.error.code)
            assertEquals(listOf(source), db.query("SELECT id FROM chat_v2_sessions") { it.text(0) })
            assertEquals(1L, db.query("SELECT count(*) FROM chat_v2_attachments") { it.long(0) }.single())
            val request = checkNotNull(prepared)
            val destination = ChatAttachmentPath.parse(request.targetPath)
            assertFalse(Files.exists(activeRoot.toPath().resolve("chat_attachments/${destination.attachmentId.value}"), NOFOLLOW_LINKS))
            assertArrayEquals(bytes, assets.read(sourcePath, bytes.size.toLong(), 1024))
        }
    }

    private fun open(): SqlDatabase = DatabaseFactory.openShared(root.resolve("chat_v2.db"), SharedDatabase.CHAT_V2, migrations)

    private fun commands(db: SqlDatabase, copies: ChatBranchAssetCopies) =
        SqlChatConversationMutations({ db }, clock = { now }, branchAssetCopies = copies)

    private suspend fun seed(db: SqlDatabase) {
        val user = ChatMessage(
            "msg_user",
            source,
            "user",
            listOf("blk_user"),
            1,
            payload = MessagePayload(
                attachments = JsonValue.parse(
                    """[{"id":"$sourceId","name":"desktop.txt","type":"file","mimeType":"text/plain","size":${bytes.size},"status":"ready","storagePath":"${sourcePath.value}","content_hash":"$hash"}]""",
                ),
            ),
        )
        val conversation = ChatConversation(
            ChatSession(source, "general_chat", now.toString(), now.toString(), details = SessionDetails(title = "Source")),
            listOf(user),
            listOf(ChatBlock("blk_user", "msg_user", "content", "success", 0, BlockDetails(content = "question"))),
        )
        SqlChatRepository(db).save(conversation)
        db.execute(
            """INSERT INTO chat_v2_attachments(id,message_id,name,type,mime_type,size,status,storage_path,content_hash,created_at,updated_at)
                VALUES('$sourceId','msg_user','desktop.txt','file','text/plain',${bytes.size},'ready','${sourcePath.value}','$hash','t','t')""",
        )
    }
}
