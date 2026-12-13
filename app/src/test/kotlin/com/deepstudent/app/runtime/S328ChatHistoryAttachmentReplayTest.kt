package com.deepstudent.app.runtime

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatAttachmentRecord
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.features.chat.api.MessagePayload
import com.deepstudent.features.chat.api.SessionDetails
import com.deepstudent.features.chat.backend.application.ChatGenerationAttempt
import com.deepstudent.features.chat.backend.application.ChatGenerationInput
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationResponse
import com.deepstudent.features.chat.data.SqlChatHistoryAttachments
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.network.HttpLimits
import com.deepstudent.platform.network.HttpResponse
import com.deepstudent.platform.network.NetworkRequest
import com.deepstudent.platform.network.NetworkTransport
import com.deepstudent.platform.network.SseEnd
import com.deepstudent.platform.network.SseLimits
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.ModelAdapter
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.providers.api.ModelProfile
import com.deepstudent.services.providers.api.ModelRuntime
import com.deepstudent.services.providers.api.ProviderCredentialStore
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderProtocolSource
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRoute
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderStreamPort
import com.deepstudent.services.providers.api.ResolvedProviderConfig
import com.deepstudent.services.providers.api.VendorConfig
import com.deepstudent.services.providers.api.VendorConnection
import com.deepstudent.services.providers.api.VendorIdentity
import com.deepstudent.services.resources.api.AttachmentContent
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStorage
import com.deepstudent.services.resources.api.AttachmentStreams
import com.deepstudent.services.resources.api.AttachmentTimes
import com.deepstudent.services.resources.api.AttachmentVerification
import com.deepstudent.services.resources.api.Attachments
import com.deepstudent.services.resources.api.ChatAttachmentId
import com.deepstudent.services.resources.api.ChatAttachmentPath
import com.deepstudent.services.resources.api.CreateAttachment
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.data.assets.ChatAttachmentAssetStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.time.Instant

class S328ChatHistoryAttachmentReplayTest {
    private val root = Files.createTempDirectory("s328-chat-replay").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val session = "sess_s328_replay"
    private val sourceBytes = "s328-desktop-file!".toByteArray()
    private val sourceHash = Digests.sha256Hex(sourceBytes)
    private val attachmentId = "att_s328_desktop"
    private val sourcePath = ChatAttachmentPath.build(ChatAttachmentId.parse(attachmentId), sourceHash)
    private val activeRoot = Files.createTempDirectory(root.toPath(), "active-").toFile()

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun desktopAttachmentWithoutResourceIdUsesVerifiedAssetInsteadOfPreview() = runBlocking {
        val db = open()
        try {
            seed(db)
            ChatAttachmentAssetStore(activeRoot).install(sourcePath, sourceBytes, 1024)
            val user = ChatMessage(
                "msg_user",
                session,
                "user",
                listOf("blk_user"),
                1,
                payload = MessagePayload(
                    attachments = JsonValue.parse(
                        """[{"id":"$attachmentId","name":"desktop.txt","type":"file","mimeType":"text/plain","size":${sourceBytes.size},"status":"ready","previewUrl":"data:text/plain;base64,ZXZpbA=="}]""",
                    ),
                ),
            )
            val plan = plan(user)
            val replay = MainGenerationAttachmentReplay(
                EmptyAttachments,
                SqlChatHistoryAttachments { db },
                MainChatAttachments(EmptyAttachments, EmptyStreams, activeRoot, unusedFiles()),
            )

            val staged = replay.prepare(plan, provider())

            assertNotNull(staged)
            assertEquals("<attachment_text>\ns328-desktop-file!\n</attachment_text>", checkNotNull(staged).text.single().text)
            assertEquals(emptyList<com.deepstudent.features.chat.api.ChatAttachmentRecord>(), staged.records)
        } finally {
            db.close()
        }
    }

    @Test fun persistedAndroidAttachmentReplaysThroughItsDistinctVfsIdOnRetryAndEdit() = runBlocking {
        val db = open()
        try {
            val bytes = "android-origin-file".toByteArray()
            val record = androidRecord(bytes, "saved-name.txt")
            seedAndroidVfs(db, record)
            val replay = vfsReplay(db, record, bytes, currentName = "saved-name.txt")
            val message = user(JsonValue.array(listOf(record.messageReference())).literal())

            val retry = replay.prepare(plan(message, ChatGenerationIntent.RetryMessage(message.id)), provider())
            val edited = replay.prepare(plan(message, ChatGenerationIntent.Edit(message.id, "edited")), provider())

            assertEquals("<attachment_text>\nandroid-origin-file\n</attachment_text>", checkNotNull(retry).text.single().text)
            assertEquals("<attachment_text>\nandroid-origin-file\n</attachment_text>", checkNotNull(edited).text.single().text)
        } finally {
            db.close()
        }
    }

    @Test fun vfsRenameDoesNotInvalidateThePersistedMessageAttachment() = runBlocking {
        val db = open()
        try {
            val bytes = "renamed-vfs-file".toByteArray()
            val record = androidRecord(bytes, "message-snapshot.txt")
            seedAndroidVfs(db, record)
            val replay = vfsReplay(db, record, bytes, currentName = "current-vfs-name.txt")
            val message = user(JsonValue.array(listOf(record.messageReference())).literal())

            val staged = replay.prepare(plan(message), provider())

            assertEquals("<attachment_text>\nrenamed-vfs-file\n</attachment_text>", checkNotNull(staged).text.single().text)
        } finally {
            db.close()
        }
    }

    @Test fun vfsResourceBindingDeletionHashAndSizeRemainVerified() = runBlocking {
        val db = open()
        try {
            val bytes = "vfs-source-protection".toByteArray()
            val record = androidRecord(bytes, "saved.txt")
            seedAndroidVfs(db, record)
            val message = user(JsonValue.array(listOf(record.messageReference())).literal())
            val wrongResource = vfsReplay(
                db,
                record,
                bytes,
                "saved.txt",
                resourceId = ResourceId.parse("res_s328_other"),
            )
            val resourceFailure = assertThrows(DstuException::class.java) {
                runBlocking { wrongResource.prepare(plan(message), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", resourceFailure.error.code)

            val wrongHash = vfsReplay(
                db,
                record,
                bytes,
                "saved.txt",
                resourceHash = "0".repeat(64),
            )
            val hashFailure = assertThrows(DstuException::class.java) {
                runBlocking { wrongHash.prepare(plan(message), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", hashFailure.error.code)

            val wrongSize = vfsReplay(db, record, bytes, "saved.txt", resourceSize = bytes.size.toLong() + 1)
            val sizeFailure = assertThrows(DstuException::class.java) {
                runBlocking { wrongSize.prepare(plan(message), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", sizeFailure.error.code)

            val deleted = vfsReplay(db, record, bytes, "saved.txt", deletedAt = "2026-12-13T00:00:00Z")
            val deletedFailure = assertThrows(DstuException::class.java) {
                runBlocking { deleted.prepare(plan(message), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", deletedFailure.error.code)
        } finally {
            db.close()
        }
    }

    @Test fun desktopTextDataUrlWithZeroSizePlaceholderUsesDecodedLength() = runBlocking {
        val db = open()
        try {
            seed(db, withAttachmentRow = false)
            val bytes = "desktop zero-size text content".toByteArray()
            val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
            val message = user(
                """[{"id":"att_text_zero","name":"zero.txt","mimeType":"text/plain","status":"ready","size":0,
                    "previewUrl":"data:text/plain;base64,$encoded","sha256":"${Digests.sha256Hex(bytes)}"}]""",
            )

            val staged = replay(db).prepare(plan(message), provider())

            assertEquals("<attachment_text>\ndesktop zero-size text content\n</attachment_text>", checkNotNull(staged).text.single().text)
        } finally {
            db.close()
        }
    }

    @Test fun desktopBase64EstimatedSizeAndDeclaredHashAreValidated() = runBlocking {
        val db = open()
        try {
            seed(db, withAttachmentRow = false)
            val bytes = "text".toByteArray()
            val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
            val estimate = encoded.length * 3 / 4
            val valid = user(
                """[{"id":"att_text_estimate","name":"estimated.txt","mimeType":"text/plain","status":"ready","size":$estimate,
                    "previewUrl":"data:text/plain;base64,$encoded","sha256":"${Digests.sha256Hex(bytes)}"}]""",
            )
            val staged = replay(db).prepare(plan(valid), provider())
            assertEquals("<attachment_text>\ntext\n</attachment_text>", checkNotNull(staged).text.single().text)

            val invalidHash = user(
                """[{"id":"att_text_bad_hash","name":"estimated.txt","mimeType":"text/plain","status":"ready","size":${bytes.size},
                    "previewUrl":"data:text/plain;base64,$encoded","sha256":"${"0".repeat(64)}"}]""",
            )
            val failure = assertThrows(DstuException::class.java) {
                runBlocking { replay(db).prepare(plan(invalidHash), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", failure.error.code)

            val invalidSize = user(
                """[{"id":"att_text_bad_size","name":"estimated.txt","mimeType":"text/plain","status":"ready","size":-1,
                    "previewUrl":"data:text/plain;base64,$encoded"}]""",
            )
            val sizeFailure = assertThrows(DstuException::class.java) {
                runBlocking { replay(db).prepare(plan(invalidSize), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", sizeFailure.error.code)

            val wrongMime = user(
                """[{"id":"att_text_bad_mime","name":"estimated.txt","mimeType":"application/json","status":"ready","size":${bytes.size},
                    "previewUrl":"data:text/plain;base64,$encoded"}]""",
            )
            val mimeFailure = assertThrows(DstuException::class.java) {
                runBlocking { replay(db).prepare(plan(wrongMime), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", mimeFailure.error.code)
        } finally {
            db.close()
        }
    }

    @Test fun zeroSizeTextPlaceholdersFollowTheExistingPreparedTextMimeRange() = runBlocking {
        val db = open()
        try {
            seed(db, withAttachmentRow = false)
            val cases = listOf(
                "text/plain" to "plain text",
                "text/markdown" to "# markdown",
                "application/json" to "{\"ok\":true}",
                "application/javascript" to "const a = 1;",
                "application/xml" to "xml content",
            )
            for ((index, item) in cases.withIndex()) {
                val (mime, content) = item
                val message = inlineUser("att_zero_$index", "file-$index.txt", mime, content.toByteArray(), 0)

                val staged = replay(db).prepare(plan(message), provider())

                assertEquals("<attachment_text>\n$content\n</attachment_text>", checkNotNull(staged).text.single().text)
            }
        } finally {
            db.close()
        }
    }

    @Test fun base64DeclaredSizeMustBeActualOrExactDesktopEstimate() = runBlocking {
        val db = open()
        try {
            seed(db, withAttachmentRow = false)
            val samples = listOf(4 to 3L, 4 to 5L, 6 to 8L)
            for ((index, sample) in samples.withIndex()) {
                val bytes = ByteArray(sample.first) { ('a'.code + it).toByte() }
                val invalid = inlineUser(
                    "att_bad_estimate_$index",
                    "estimated-$index.txt",
                    "text/plain",
                    bytes,
                    sample.second,
                )
                val failure = assertThrows(DstuException::class.java) {
                    runBlocking { replay(db).prepare(plan(invalid), provider()) }
                }
                assertEquals("ATTACHMENT_REFERENCE_CHANGED", failure.error.code)
            }
        } finally {
            db.close()
        }
    }

    @Test fun declaredReadyAttachmentWithoutAnyUsableSourceFailsAndMetadataOnlyReferenceRemainsEmpty() = runBlocking {
        val db = open()
        try {
            seed(db, withAttachmentRow = false)
            val declared = user("""[{"id":"att_missing","name":"missing.txt","mimeType":"text/plain","status":"ready"}]""")
            val failure = assertThrows(DstuException::class.java) {
                runBlocking { replay(db).prepare(plan(declared), provider()) }
            }
            assertEquals("ATTACHMENT_NOT_FOUND", failure.error.code)

            val legacyReference = user("""[{"id":"legacy_no_file"}]""")
            assertNull(replay(db).prepare(plan(legacyReference), provider()))
        } finally {
            db.close()
        }
    }

    @Test fun mixedVfsAndDesktopAttachmentsRetainHistoryOrder() = runBlocking {
        val db = open()
        try {
            seed(db)
            ChatAttachmentAssetStore(activeRoot).install(sourcePath, sourceBytes, 1024)
            val vfsBytes = "s328-vfs-file".toByteArray()
            val vfsResource = ResourceId.parse("res_s328_vfs")
            val vfs = AttachmentMetadata(
                "att_s328_vfs",
                vfsResource,
                "android.txt",
                "text/plain",
                AttachmentStorage(vfsBytes.size.toLong(), Digests.sha256Hex(vfsBytes), null),
                AttachmentTimes("t", "t", null),
            )
            val resources = object : Attachments by EmptyAttachments {
                override suspend fun resolve(resourceId: ResourceId): AttachmentMetadata? = vfs.takeIf { resourceId == vfsResource }
            }
            val streams = object : AttachmentStreams by EmptyStreams {
                override suspend fun copyTo(
                    id: String,
                    output: OutputStream,
                    includeDeleted: Boolean,
                    onProgress: (Long) -> Unit,
                ): AttachmentMetadata? {
                    if (id != vfs.id) return null
                    output.write(vfsBytes)
                    return vfs
                }
            }
            val user = user(
                """[{"id":"$attachmentId","name":"desktop.txt","mimeType":"text/plain","previewUrl":"data:text/plain;base64,ZXZpbA=="},
                    {"id":"${vfs.id}","resourceId":"${vfsResource.value}","name":"android.txt","mimeType":"text/plain"}]""",
            )
            val replay = replay(db, resources, streams)

            val staged = checkNotNull(replay.prepare(plan(user), provider()))

            assertEquals(
                listOf("<attachment_text>\ns328-desktop-file!\n</attachment_text>", "<attachment_text>\ns328-vfs-file\n</attachment_text>"),
                staged.text.map { it.text },
            )
        } finally {
            db.close()
        }
    }

    @Test fun validInlineHistoryUsesTheSameAttachmentPreparation() = runBlocking {
        val db = open()
        try {
            seed(db, withAttachmentRow = false)
            val inline = "s328-inline-file".toByteArray()
            val encoded = java.util.Base64.getEncoder().encodeToString(inline)
            val message = user(
                """[{"id":"att_inline","name":"inline.txt","mimeType":"text/plain","size":${inline.size},"previewUrl":"data:text/plain;base64,$encoded"}]""",
            )
            val staged = checkNotNull(replay(db).prepare(plan(message), provider()))

            assertEquals("<attachment_text>\ns328-inline-file\n</attachment_text>", staged.text.single().text)
        } finally {
            db.close()
        }
    }

    @Test fun externalPreviewIsRejectedBeforeGenerationAndExplicitClearDoesNotReplay() = runBlocking {
        val db = open()
        try {
            seed(db)
            val external =
                user("""[{"id":"att_external","name":"link.txt","mimeType":"text/plain","previewUrl":"https://preview.example/file"}]""")
            val failure = assertThrows(DstuException::class.java) {
                runBlocking { replay(db).prepare(plan(external), provider()) }
            }
            assertEquals("ATTACHMENT_NOT_FOUND", failure.error.code)

            val cleared = plan(
                user("""[{"id":"$attachmentId","name":"desktop.txt","storagePath":"${sourcePath.value}"}]"""),
                ChatGenerationIntent.Edit("msg_user", "edited"),
                ChatAttachmentOptions(emptyList(), images = false, audio = false),
            )

            assertNull(replay(db).prepare(cleared, provider()))
        } finally {
            db.close()
        }
    }

    @Test fun crossMessageRowsWrongPathsAndWrongHashesAreRejectedBeforeFileRead() = runBlocking {
        val db = open()
        try {
            seed(db)
            ChatAttachmentAssetStore(activeRoot).install(sourcePath, sourceBytes, 1024)
            val metadata = """[{"id":"$attachmentId","name":"desktop.txt","mimeType":"text/plain"}]"""
            val replay = replay(db)
            val crossMessage = user(metadata, messageId = "msg_other")
            val ownerFailure = assertThrows(DstuException::class.java) {
                runBlocking { replay.prepare(plan(crossMessage), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", ownerFailure.error.code)

            db.execute(
                "UPDATE chat_v2_attachments SET storage_path='active/chat_attachments/att_other/$sourceHash' WHERE id='$attachmentId'",
            )
            val pathFailure = assertThrows(DstuException::class.java) {
                runBlocking { replay.prepare(plan(user(metadata)), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", pathFailure.error.code)

            db.execute(
                "UPDATE chat_v2_attachments SET storage_path='${sourcePath.value}',content_hash='${"0".repeat(
                    64,
                )}' WHERE id='$attachmentId'",
            )
            val hashFailure = assertThrows(DstuException::class.java) {
                runBlocking { replay.prepare(plan(user(metadata)), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", hashFailure.error.code)
        } finally {
            db.close()
        }
    }

    @Test fun repeatedHistoricalAttachmentIdentityIsRejected() = runBlocking {
        val db = open()
        try {
            seed(db)
            ChatAttachmentAssetStore(activeRoot).install(sourcePath, sourceBytes, 1024)
            val repeated = user(
                """[{"id":"$attachmentId","name":"desktop.txt","mimeType":"text/plain"},
                    {"id":"$attachmentId","name":"other.txt","mimeType":"text/plain","previewUrl":"data:text/plain;base64,ZXZpbA=="}]""",
            )
            val failure = assertThrows(DstuException::class.java) {
                runBlocking { replay(db).prepare(plan(repeated), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", failure.error.code)
        } finally {
            db.close()
        }
    }

    @Test fun damagedAndOversizedPersistentAssetsFailWithoutChangingSourceBytes() = runBlocking {
        val db = open()
        try {
            seed(db)
            ChatAttachmentAssetStore(activeRoot).install(sourcePath, sourceBytes, 1024)
            val sourceFile = activeRoot.toPath().resolve("chat_attachments/${sourcePath.attachmentId.value}/${sourcePath.sha256}")
            val damaged = sourceBytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            Files.write(sourceFile, damaged)
            val replay = replay(db)
            val metadata = """[{"id":"$attachmentId","name":"desktop.txt","mimeType":"text/plain"}]"""

            val damagedFailure = assertThrows(DstuException::class.java) {
                runBlocking { replay.prepare(plan(user(metadata)), provider()) }
            }
            assertEquals("ATTACHMENT_REFERENCE_CHANGED", damagedFailure.error.code)
            assertArrayEquals(damaged, Files.readAllBytes(sourceFile))

            db.execute("UPDATE chat_v2_attachments SET size=${20L * 1024 * 1024 + 1} WHERE id='$attachmentId'")
            val budgetFailure = assertThrows(DstuException::class.java) {
                runBlocking { replay.prepare(plan(user(metadata)), provider()) }
            }
            assertEquals("ATTACHMENT_BUDGET", budgetFailure.error.code)
            assertArrayEquals(damaged, Files.readAllBytes(sourceFile))
        } finally {
            db.close()
        }
    }

    private fun androidRecord(bytes: ByteArray, name: String): ChatAttachmentRecord {
        val hash = Digests.sha256Hex(bytes)
        val source = DraftAttachmentReference(ResourceId.parse("res_s328_vfs"), "file_s328_vfs", hash, name)
        val id = "att_s328_android_chat"
        val path = ChatAttachmentPath.build(ChatAttachmentId.parse(id), hash)
        return ChatAttachmentRecord(id, source, "document", "text/plain", bytes.size.toLong(), path.value)
    }

    private suspend fun seedAndroidVfs(db: SqlDatabase, record: ChatAttachmentRecord) {
        val user = ChatMessage(
            "msg_user",
            session,
            "user",
            listOf("blk_user"),
            1,
            payload = MessagePayload(attachments = JsonValue.array(listOf(record.messageReference()))),
        )
        val conversation = ChatConversation(
            ChatSession(
                session,
                "general_chat",
                "2026-12-13T00:00:00Z",
                "2026-12-13T00:00:00Z",
                details = SessionDetails(title = "Android"),
            ),
            listOf(user),
            listOf(ChatBlock("blk_user", "msg_user", "content", "success", 0, BlockDetails(content = "question"))),
        )
        SqlChatRepository(db).save(conversation)
        db.execute(
            """INSERT INTO chat_v2_attachments(id,message_id,name,type,mime_type,size,status,storage_path,content_hash,created_at,updated_at)
                VALUES('${record.id}','msg_user','${record.source.name}','${record.kind}','${record.mediaType}',${record.size},
                'ready','${record.storagePath}','${record.source.sha256}','t','t')""",
        )
    }

    private fun vfsReplay(
        db: SqlDatabase,
        record: ChatAttachmentRecord,
        bytes: ByteArray,
        currentName: String,
        resourceId: ResourceId = record.source.resourceId,
        resourceHash: String = record.source.sha256,
        resourceSize: Long = bytes.size.toLong(),
        deletedAt: String? = null,
    ): MainGenerationAttachmentReplay {
        val metadata = AttachmentMetadata(
            record.source.attachmentId,
            resourceId,
            currentName,
            record.mediaType,
            AttachmentStorage(resourceSize, resourceHash, null),
            AttachmentTimes("t", "t", deletedAt),
        )
        val resources = object : Attachments by EmptyAttachments {
            override suspend fun resolve(resourceId: ResourceId): AttachmentMetadata? =
                metadata.takeIf { resourceId == record.source.resourceId }
        }
        val streams = object : AttachmentStreams by EmptyStreams {
            override suspend fun copyTo(
                id: String,
                output: OutputStream,
                includeDeleted: Boolean,
                onProgress: (Long) -> Unit,
            ): AttachmentMetadata? {
                if (id != metadata.id) return null
                output.write(bytes)
                return metadata
            }
        }
        return replay(db, resources, streams)
    }

    private fun replay(db: SqlDatabase, resources: Attachments = EmptyAttachments, streams: AttachmentStreams = EmptyStreams) =
        MainGenerationAttachmentReplay(
            resources,
            SqlChatHistoryAttachments { db },
            MainChatAttachments(resources, streams, activeRoot, unusedFiles()),
        )

    private fun inlineUser(id: String, name: String, mime: String, bytes: ByteArray, declaredSize: Long) = ChatMessage(
        "msg_user",
        session,
        "user",
        listOf("blk_user"),
        1,
        payload = MessagePayload(
            attachments = JsonValue.array(
                listOf(
                    JsonValue.obj(
                        "id" to JsonValue.text(id),
                        "name" to JsonValue.text(name),
                        "mimeType" to JsonValue.text(mime),
                        "status" to JsonValue.text("ready"),
                        "size" to JsonValue.integer(declaredSize),
                        "previewUrl" to JsonValue.text(
                            "data:$mime;base64,${java.util.Base64.getEncoder().encodeToString(bytes)}",
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun user(attachments: String, messageId: String = "msg_user") = ChatMessage(
        messageId,
        session,
        "user",
        listOf("blk_user"),
        1,
        payload = MessagePayload(attachments = JsonValue.parse(attachments)),
    )

    private fun open(): SqlDatabase = DatabaseFactory.openShared(root.resolve("chat_v2.db"), SharedDatabase.CHAT_V2, migrations)

    private suspend fun seed(db: SqlDatabase, withAttachmentRow: Boolean = true) {
        val user = ChatMessage(
            "msg_user",
            session,
            "user",
            listOf("blk_user"),
            1,
            payload = MessagePayload(attachments = JsonValue.parse("""[{"id":"$attachmentId"}]""")),
        )
        val conversation = ChatConversation(
            ChatSession(
                session,
                "general_chat",
                "2026-12-13T00:00:00Z",
                "2026-12-13T00:00:00Z",
                details = SessionDetails(title = "Desktop"),
            ),
            listOf(user),
            listOf(ChatBlock("blk_user", "msg_user", "content", "success", 0, BlockDetails(content = "question"))),
        )
        SqlChatRepository(db).save(conversation)
        if (withAttachmentRow) {
            db.execute(
                """INSERT INTO chat_v2_attachments(id,message_id,name,type,mime_type,size,status,storage_path,content_hash,created_at,updated_at)
                    VALUES('$attachmentId','msg_user','desktop.txt','file','text/plain',${sourceBytes.size},'ready','${sourcePath.value}','$sourceHash','t','t')""",
            )
        }
    }

    private fun plan(
        user: ChatMessage,
        intent: ChatGenerationIntent = ChatGenerationIntent.RetryMessage(user.id),
        attachments: ChatAttachmentOptions? = null,
    ): ChatGenerationPlan {
        val revision = "a".repeat(64)
        val request = ChatGenerationRequest(
            "retry_s328",
            session,
            revision,
            intent,
            listOf(ChatGenerationModel("model", "cfg_model", JsonValue.obj())),
            attachments,
        )
        return ChatGenerationPlan(
            request,
            ChatGenerationAttempt(TaskId.parse("task_s328_replay"), 1, revision, Instant.parse("2026-12-13T00:00:00Z")),
            ChatGenerationInput(user, "question", null),
            ChatGenerationResponse("msg_assistant", emptyList(), false),
        )
    }

    private fun provider(): ResolvedProviderConfig {
        val vendor = VendorConfig(VendorIdentity("vendor", "custom"), VendorConnection("https://provider.example.test/v1"))
        val profile =
            ModelProfile(
                "model",
                "vendor",
                "test-model",
                protocol = ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
                adapter = ModelAdapter.GENERAL,
            )
        val runtime = ModelRuntime(capabilities = ModelCapabilities(text = true))
        return ResolvedProviderConfig(
            vendor,
            profile,
            runtime,
            "custom",
            "custom",
            ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
            ProviderProtocolSource.DEFAULT,
            ProviderRoute(
                "https://provider.example.test/v1",
                "https://provider.example.test/v1/chat/completions",
                AuthMode.NONE,
                null,
                emptyList(),
                "general",
            ),
        )
    }

    private fun unusedFiles() = MainDeepSeekFiles(
        object : NetworkTransport {
            override suspend fun execute(request: NetworkRequest, limits: HttpLimits): HttpResponse = error("unused")
            override suspend fun streamSse(
                request: NetworkRequest,
                limits: SseLimits,
                onResponse: suspend (com.deepstudent.platform.network.ResponseHead) -> Unit,
                onEvent: suspend (com.deepstudent.platform.network.SseEvent) -> Unit,
            ): SseEnd = error("unused")
            override fun close() = Unit
        },
        ProviderCredentialStore { error("unused") },
    )

    private object EmptyAttachments : Attachments {
        override suspend fun create(command: CreateAttachment): AttachmentMetadata = error("unused")
        override suspend fun get(id: String, includeDeleted: Boolean): AttachmentContent? = null
        override suspend fun resolve(resourceId: ResourceId): AttachmentMetadata? = null
        override suspend fun rename(id: String, name: String): AttachmentMetadata = error("unused")
        override suspend fun delete(id: String): AttachmentMetadata = error("unused")
        override suspend fun restore(id: String): AttachmentMetadata = error("unused")
        override suspend fun verify(id: String): AttachmentVerification = AttachmentVerification.NOT_FOUND
    }

    private object EmptyStreams : AttachmentStreams {
        override suspend fun createStream(
            request: StreamAttachmentRequest,
            input: InputStream,
            onProgress: (Long) -> Unit,
        ): AttachmentMetadata = error("unused")

        override suspend fun copyTo(
            id: String,
            output: OutputStream,
            includeDeleted: Boolean,
            onProgress: (Long) -> Unit,
        ): AttachmentMetadata? = null
    }
}
