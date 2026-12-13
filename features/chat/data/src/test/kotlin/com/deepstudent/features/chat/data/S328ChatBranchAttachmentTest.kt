package com.deepstudent.features.chat.data

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatMessageTarget
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class S328ChatBranchAttachmentTest {
    private val root = Files.createTempDirectory("s328-branch-attachment").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val now = Instant.parse("2026-12-13T00:00:00Z")
    private val bytes = "s328-branch-file".toByteArray()
    private val hash = Digests.sha256Hex(bytes)
    private val sourcePath = "active/chat_attachments/att_source/$hash"
    private val source = "sess_s328_branch"

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun branchOwnsItsCopiedAttachmentPathInSqlAndMessageJson() = runBlocking {
        val branch = open().use { db ->
            seed(db)
            val copies = object : ChatBranchAssetCopies {
                override suspend fun copy(value: ChatBranchAssetCopy): Boolean = true
                override suspend fun remove(value: ChatBranchAssetCopy) = Unit
            }
            val commands = SqlChatConversationMutations({ db }, clock = { now }, branchAssetCopies = copies)
            val view = checkNotNull(commands.snapshot(source))
            commands.branch(ChatMessageTarget(source, "msg_user", view.revision))
        }

        val copiedId = branch.ids.attachments.getValue("att_source")
        val expectedPath = "active/chat_attachments/$copiedId/$hash"
        open().use { db ->
            val branchMessageId = branch.ids.messages.getValue("msg_user")
            val branchRow = db.query(
                "SELECT storage_path FROM chat_v2_attachments WHERE id='$copiedId' AND message_id='$branchMessageId'",
            ) { it.text(0) }.single()
            val message = SqlChatRepository(db).load(branch.sessionId)!!.messages.single()
            val messagePath = (
                (((message.payload.attachments as JsonValue.Array).values.single()) as JsonValue.Object)
                    ["storagePath"] as JsonValue.Text
                ).value
            val originalPath = db.query("SELECT storage_path FROM chat_v2_attachments WHERE id='att_source'") { it.text(0) }.single()
            assertEquals(expectedPath, branchRow)
            assertEquals(expectedPath, messagePath)
            assertEquals(sourcePath, originalPath)
            assertNotEquals(sourcePath, branchRow)
        }
    }

    private fun open(): SqlDatabase = DatabaseFactory.openShared(root.resolve("chat_v2.db"), SharedDatabase.CHAT_V2, migrations)

    private suspend fun seed(db: SqlDatabase) {
        val user = ChatMessage(
            "msg_user",
            source,
            "user",
            listOf("blk_user"),
            1,
            payload = com.deepstudent.features.chat.api.MessagePayload(
                attachments = JsonValue.parse(
                    """[{"id":"att_source","name":"desktop.txt","storagePath":"$sourcePath","content_hash":"$hash"}]""",
                ),
            ),
        )
        val conversation = ChatConversation(
            ChatSession(
                source,
                "general_chat",
                now.toString(),
                now.toString(),
                details = com.deepstudent.features.chat.api.SessionDetails(title = "Source"),
            ),
            listOf(user),
            listOf(ChatBlock("blk_user", "msg_user", "content", "success", 0, BlockDetails(content = "question"))),
        )
        SqlChatRepository(db).save(conversation)
        db.execute(
            """INSERT INTO chat_v2_attachments(id,message_id,name,type,mime_type,size,status,storage_path,content_hash,created_at,updated_at)
                VALUES('att_source','msg_user','desktop.txt','file','text/plain',${bytes.size},'ready','$sourcePath','$hash','t','t')""",
        )
    }
}
