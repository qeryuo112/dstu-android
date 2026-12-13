package com.deepstudent.app.workspace

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.editor.EditorTestHost
import com.deepstudent.app.runtime.chatConversation
import com.deepstudent.app.runtime.tools.s318Request
import com.deepstudent.app.runtime.tools.s318Sse
import com.deepstudent.app.runtime.tools.withS318FormalChat
import com.deepstudent.app.script.awaitTerminal
import com.deepstudent.app.sync.MainSyncDatabaseSources
import com.deepstudent.app.sync.MainSyncFactory
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatMessageTarget
import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.platform.security.AndroidKeystoreKeyWrapper
import com.deepstudent.platform.security.SecurityFactory
import com.deepstudent.services.resources.api.ChatAttachmentPath
import com.deepstudent.services.resources.api.CreateAttachment
import com.deepstudent.services.resources.data.assets.ChatAttachmentAssetStore
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.sync.api.PairingMode
import com.deepstudent.services.sync.api.PairingRequest
import com.deepstudent.services.sync.api.SyncError
import com.deepstudent.services.sync.api.SyncResult
import com.deepstudent.services.sync.backend.PairingService
import com.deepstudent.services.sync.backend.RepositoryEncryption
import com.deepstudent.services.sync.data.LocalSyncStore
import com.deepstudent.services.sync.data.WebDavProviderFactory
import com.deepstudent.services.sync.data.capture.SyncCaptureRegistry
import com.deepstudent.services.sync.data.transfer.DsbkSyncCryptography
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class S328ChatSyncDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val host = EditorTestHost()
    private var hostStarted = false

    @Test(timeout = 330_000)
    fun desktopSessionContinuesAndReturnsWithAttachments() = runBlocking {
        requireIsolatedTarget()
        val input = readInputs()
        val app = context.applicationContext as DstuApplication
        val storage = app.storage()
        val chat = storage.chatDatabase()
        expect(
            chat.query("SELECT COUNT(*) FROM chat_v2_sessions WHERE id=?", listOf(SqlValue.Text(input.sessionId))) {
                it.long(0)
            }.single() == 0L,
            "INITIAL_SESSION_ALREADY_PRESENT",
        )

        val token = UUID.randomUUID().toString()
        val root = File(context.cacheDir.canonicalFile, "s328-device-$token")
        val alias = "com.deepstudent.app.s328.$token"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var androidResourceId: String? = null
        try {
            expect(root.mkdirs(), "TEMPORARY_ROOT_UNAVAILABLE")
            SecurityFactory.create(File(root, "security"), alias).use { security ->
                val configuration = LocalSyncStore(File(root, "configuration"), security.credentials)
                val providers = WebDavProviderFactory(allowLoopbackHttp = true)
                val encryption = RepositoryEncryption(DsbkSyncCryptography(security.dsbk))
                val endpoint = "http://127.0.0.1:${input.port}/dav/"
                stage("pairing") {
                    val password = PUBLIC_FIXTURE_PASSWORD.toCharArray()
                    val request = PairingRequest(endpoint, PUBLIC_FIXTURE_USERNAME, REPOSITORY, password)
                    val result = PairingService(configuration, configuration, providers, encryption = encryption)
                        .pair(PairingMode.JOIN, request)
                    if (result !is SyncResult.Success) fail("PAIRING_FAILED_${(result as SyncResult.Failure).error.name}")
                    expect(password.all { it == '\u0000' }, "PAIRING_SECRET_NOT_CLEARED")
                }

                val lockDirectory = File(root, "locks").apply { expect(mkdirs(), "LOCK_DIRECTORY_UNAVAILABLE") }
                val migration = BundledMigrationSource(context)
                val transfer = MainSyncFactory(encryption, migration).open(
                    storage.databaseForSync(),
                    storage.activeRoot.resolve("vfs_blobs"),
                    configuration,
                    providers,
                    scope,
                    lockDirectory,
                    MainSyncDatabaseSources(storage::incomingDecksDatabaseForSync, storage::allDatabasesForSync),
                )

                stage("initial-sync") { synchronize(transfer) }
                val ports = app.chatConversation()
                val imported = stage("history-readback") {
                    val view = checkNotNull(ports.history.snapshot(input.sessionId))
                    assertDesktopHistory(storage, view.conversation, input, 2)
                    assertNoLocalRuntimeRows(chat, input.sessionId)
                    view
                }

                stage("workspace-open") {
                    openImportedSession(input.sessionId)
                    assertVisibleAnswer()
                }
                stage("variant-selection") {
                    selectVariant("var_s328_desktop_a")
                    expectActiveVariant("var_s328_desktop_a")
                    selectVariant("var_s328_desktop_b")
                    expectActiveVariant("var_s328_desktop_b")
                    val selected = checkNotNull(ports.history.snapshot(input.sessionId))
                    assertDesktopHistory(storage, selected.conversation, input, 2)
                }

                withS318FormalChat(app) {
                    val peer = peer(
                        { reply("s328-branch-answer") },
                        { reply("s328-android-answer") },
                    )
                    stage("branch-retry") {
                        val source = checkNotNull(ports.history.snapshot(input.sessionId))
                        val sourceAssistant = source.conversation.messages.single { it.id == DESKTOP_ASSISTANT_ID }
                        expect(sourceAssistant.links.activeVariantId == DESKTOP_VARIANT_B, "SOURCE_ACTIVE_VARIANT_CHANGED")
                        val branch = ports.history.branch(
                            ChatMessageTarget(input.sessionId, sourceAssistant.id, source.revision),
                        )
                        expect(branch.sessionId != input.sessionId, "BRANCH_SESSION_NOT_INDEPENDENT")
                        val branchUserId = branch.ids.messages.getValue(DESKTOP_USER_ID)
                        val branchAssistantId = branch.ids.messages.getValue(DESKTOP_ASSISTANT_ID)
                        val branchAttachmentId = branch.ids.attachments.getValue(input.attachmentId)
                        expect(
                            branchAssistantId != DESKTOP_ASSISTANT_ID && branchUserId != DESKTOP_USER_ID,
                            "BRANCH_MESSAGE_IDS_NOT_REMAPPED",
                        )
                        expect(branchAttachmentId != input.attachmentId, "BRANCH_ATTACHMENT_ID_NOT_REMAPPED")
                        val branchConversation = checkNotNull(ports.history.snapshot(branch.sessionId)).conversation
                        val branchRow = requireAttachment(chat, branchAttachmentId)
                        expect(
                            branchRow.messageId == branchUserId && branchRow.name == DESKTOP_ATTACHMENT_NAME &&
                                branchRow.contentHash == input.attachmentHash &&
                                branchRow.storagePath == "active/chat_attachments/$branchAttachmentId/${input.attachmentHash}" &&
                                branchRow.storagePath != originalAttachmentRow(chat, input).storagePath,
                            "BRANCH_ATTACHMENT_ROW_NOT_INDEPENDENT",
                        )
                        assertAttachmentBytes(storage, branchRow, DESKTOP_ATTACHMENT_BYTES, input.attachmentHash)
                        assertBranchHistory(branchConversation, branchUserId, branchAssistantId, branchAttachmentId)

                        val model = model(peer, name = "fixture-s328-retry", supportsTools = false)
                        val task = ports.generation.submit(
                            ChatGenerationRequest(
                                "s328-branch-${UUID.randomUUID()}",
                                branch.sessionId,
                                checkNotNull(ports.history.snapshot(branch.sessionId)).revision,
                                ChatGenerationIntent.RetryMessage(branchAssistantId),
                                listOf(model),
                            ),
                        ).taskId
                        val body = peer.s318Request(model) { tools ->
                            expect(tools == null, "RETRY_REQUEST_ADVERTISED_TOOLS")
                        }
                        assertRequestContains(body, DESKTOP_QUESTION, DESKTOP_ATTACHMENT_TEXT, "BRANCH_RETRY_MISSING_SOURCE")
                        expectCompleted(app, task)
                        expect(peer.requestCount == 1, "UNEXPECTED_MODEL_REQUEST_COUNT_AFTER_RETRY")
                        val retried = checkNotNull(ports.history.snapshot(branch.sessionId)).conversation
                        expect(
                            retried.messages.any { it.id == branchAssistantId } && retried.blocks.any {
                                it.messageId == branchAssistantId && it.details.content == BRANCH_ANSWER
                            },
                            "BRANCH_RETRY_NOT_PERSISTED",
                        )
                        val originalAfterRetry = checkNotNull(ports.history.snapshot(input.sessionId))
                        assertDesktopHistory(storage, originalAfterRetry.conversation, input, 2)
                        expect(
                            originalAfterRetry.conversation.messages.map(ChatMessage::id).toSet() ==
                                imported.conversation.messages.map(ChatMessage::id).toSet(),
                            "RETRY_CHANGED_ORIGINAL_SESSION",
                        )
                    }

                    stage("original-send") {
                        val before = checkNotNull(ports.history.snapshot(input.sessionId))
                        val attachmentBytes = ANDROID_ATTACHMENT_BYTES.copyOf()
                        val created = storage.attachments.create(CreateAttachment(ANDROID_ATTACHMENT_NAME, "text/plain", attachmentBytes))
                        androidResourceId = created.resourceId.value
                        val reference = DraftAttachmentReference(created.resourceId, created.id, created.sha256, created.name)
                        val options = ChatAttachmentOptions(listOf(reference), images = false, audio = false)
                        val model = model(peer, name = "fixture-s328-send", supportsTools = false)
                        val task = ports.generation.submit(
                            ChatGenerationRequest(
                                "s328-send-${UUID.randomUUID()}",
                                input.sessionId,
                                before.revision,
                                ChatGenerationIntent.Send(ANDROID_QUESTION),
                                listOf(model),
                                options,
                            ),
                        ).taskId
                        val body = peer.s318Request(model) { tools ->
                            expect(tools == null, "SEND_REQUEST_ADVERTISED_TOOLS")
                        }
                        assertRequestContains(body, ANDROID_QUESTION, ANDROID_ATTACHMENT_TEXT, "ANDROID_SEND_MISSING_SOURCE")
                        expectCompleted(app, task)
                        expect(peer.requestCount == 2, "UNEXPECTED_MODEL_REQUEST_COUNT")
                        val sent = checkNotNull(ports.history.snapshot(input.sessionId)).conversation
                        assertAndroidContinuation(storage, sent, input, created.resourceId.value)
                    }
                }

                stage("local-runtime-sync") {
                    val afterSend = checkNotNull(ports.history.snapshot(input.sessionId)).conversation
                    val androidUser = afterSend.messages.single { message ->
                        message.role == "user" && afterSend.blocks.any {
                            it.messageId == message.id && it.details.content == ANDROID_QUESTION
                        }
                    }
                    insertLocalRuntimeMarker(chat, input.sessionId, androidUser.id)
                    synchronize(transfer)
                    assertLocalRuntimeMarker(chat, input.sessionId)
                    val synchronized = checkNotNull(ports.history.snapshot(input.sessionId)).conversation
                    assertDesktopHistory(storage, synchronized, input, 4)
                    assertAndroidContinuation(storage, synchronized, input, checkNotNull(androidResourceId))
                    expectNoPrivateMarkerInConversation(synchronized)
                    assertNoLocalRuntimeChanges(chat, input.sessionId)
                }

                stage("repeat-sync") {
                    val before = checkNotNull(ports.history.snapshot(input.sessionId)).conversation
                    val ids = before.messages.map(ChatMessage::id)
                    synchronize(transfer)
                    val after = checkNotNull(ports.history.snapshot(input.sessionId)).conversation
                    assertDesktopHistory(storage, after, input, 4)
                    expect(after.messages.map(ChatMessage::id) == ids, "REPEATED_SYNC_ADDED_MESSAGES")
                    assertAndroidContinuation(storage, after, input, checkNotNull(androidResourceId))
                    assertLocalRuntimeMarker(chat, input.sessionId)
                    expectNoPrivateMarkerInConversation(after)
                    assertNoLocalRuntimeChanges(chat, input.sessionId)
                }
            }
        } finally {
            stage("cleanup") {
                scope.cancel()
                if (hostStarted) host.close()
                AndroidKeystoreKeyWrapper(alias).deleteKey()
                if (root.exists()) expect(root.deleteRecursively(), "TEMPORARY_ROOT_CLEANUP_FAILED")
            }
        }
    }

    private fun requireIsolatedTarget() {
        expect(context.packageName == APP_ID, "WRONG_TEST_TARGET_PACKAGE")
        val app = context.applicationContext as DstuApplication
        expect(app.packageName == APP_ID, "WRONG_APPLICATION_PACKAGE")
    }

    private fun readInputs(): S328Inputs {
        val arguments = InstrumentationRegistry.getArguments()
        val port = arguments.getString("s328Port")?.toIntOrNull()
        val sessionId = arguments.getString("s328SessionId")
        val attachmentId = arguments.getString("s328AttachmentId")
        val attachmentHash = arguments.getString("s328AttachmentHash")
        val memoryNoteId = arguments.getString("s328MemoryNoteId")
        val memoryResourceId = arguments.getString("s328MemoryResourceId")
        val memoryHash = arguments.getString("s328MemoryHash")
        expect(port != null && port in 1..65535, "INVALID_INSTRUMENTATION_PORT")
        expect(sessionId == DESKTOP_SESSION_ID, "UNEXPECTED_SYNTHETIC_SESSION")
        expect(attachmentId?.matches(Regex("[A-Za-z0-9_-]{1,128}")) == true, "INVALID_DESKTOP_ATTACHMENT_ID")
        expect(attachmentHash?.matches(Regex("[a-f0-9]{64}")) == true, "INVALID_DESKTOP_ATTACHMENT_HASH")
        expect(memoryNoteId?.matches(Regex("[A-Za-z0-9_-]{1,128}")) == true, "INVALID_MEMORY_NOTE_ID")
        expect(memoryResourceId?.matches(Regex("[A-Za-z0-9_-]{1,128}")) == true, "INVALID_MEMORY_RESOURCE_ID")
        expect(memoryHash?.matches(Regex("[a-f0-9]{64}")) == true, "INVALID_MEMORY_HASH")
        return S328Inputs(
            port = checkNotNull(port),
            sessionId = checkNotNull(sessionId),
            attachmentId = checkNotNull(attachmentId),
            attachmentHash = checkNotNull(attachmentHash),
            memoryNoteId = checkNotNull(memoryNoteId),
            memoryResourceId = checkNotNull(memoryResourceId),
            memoryHash = checkNotNull(memoryHash),
        )
    }

    private suspend fun openImportedSession(sessionId: String) {
        val ports = (context.applicationContext as DstuApplication).workspace()
        hostStarted = true
        host.start()
        awaitTag("workspace-open-chat")
        compose.onNodeWithTag("workspace-open-chat").performScrollTo().performClick()
        awaitTag("native-workspace")
        if (compose.onAllNodesWithTag("workspace-tab-chat").fetchSemanticsNodes().isNotEmpty()) {
            runCatching { compose.onNodeWithTag("workspace-tab-chat").performScrollTo().performClick() }
        }
        awaitTag("chat-surface")
        awaitTag("chat-session-$sessionId")
        compose.onNodeWithTag("chat-session-$sessionId").performScrollTo().performClick()
        awaitTag("chat-block-toggle-$DESKTOP_VARIANT_B_BLOCK")
        expect(ports.workspace.state.value.layout.panels.any { it.resource?.id == sessionId }, "WORKSPACE_DID_NOT_OPEN_SESSION")
    }

    private fun assertVisibleAnswer() {
        val tag = "chat-block-toggle-$DESKTOP_VARIANT_B_BLOCK"
        compose.onNodeWithTag(tag).assertIsDisplayed()
        val rendered = compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.Text]
            .joinToString(separator = " ") { it.text }
        expect(rendered.contains(DESKTOP_VARIANT_B_TEXT), "WORKSPACE_ANSWER_CONTENT_NOT_VISIBLE")
    }

    private fun selectVariant(id: String) {
        compose.onNodeWithTag("chat-variant-select-$id").performScrollTo().performClick()
    }

    private fun expectActiveVariant(id: String) {
        val tag = "chat-variant-$id"
        compose.waitUntil(30_000) {
            runCatching {
                compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.Text]
                    .any { it.text.startsWith("●") }
            }.getOrDefault(false)
        }
    }

    private suspend fun assertDesktopHistory(
        storage: com.deepstudent.app.storage.MainStorageResources,
        conversation: com.deepstudent.features.chat.api.ChatConversation,
        input: S328Inputs,
        expectedMessages: Int,
    ) {
        expect(
            conversation.session.id == input.sessionId && conversation.session.details.title == DESKTOP_TITLE,
            "DESKTOP_SESSION_IDENTITY_CHANGED",
        )
        expect(conversation.messages.size == expectedMessages, "DESKTOP_MESSAGE_COUNT_CHANGED")
        val user = conversation.messages.singleOrNull { it.id == DESKTOP_USER_ID }
        val assistant = conversation.messages.singleOrNull { it.id == DESKTOP_ASSISTANT_ID }
        expect(user?.role == "user" && assistant?.role == "assistant", "DESKTOP_MESSAGES_MISSING")
        val userMessage = checkNotNull(user)
        val assistantMessage = checkNotNull(assistant)
        val userBlocks = conversation.blocks.filter { it.messageId == userMessage.id }
        val assistantBlocks = conversation.blocks.filter { it.messageId == assistantMessage.id }
        expect(userBlocks.any { it.details.content == DESKTOP_QUESTION }, "DESKTOP_QUESTION_CHANGED")
        expect(
            assistantBlocks.any { it.id == DESKTOP_VARIANT_A_BLOCK && it.details.content == DESKTOP_VARIANT_A_TEXT } &&
                assistantBlocks.any { it.id == DESKTOP_VARIANT_B_BLOCK && it.details.content == DESKTOP_VARIANT_B_TEXT },
            "DESKTOP_VARIANT_CONTENT_CHANGED",
        )
        expect(assistantMessage.links.activeVariantId == DESKTOP_VARIANT_B, "DESKTOP_ACTIVE_VARIANT_CHANGED")
        val variants = assistantMessage.variantItems().orEmpty().associateBy { it.id }
        expect(
            variants.keys == setOf(DESKTOP_VARIANT_A, DESKTOP_VARIANT_B) &&
                variants[DESKTOP_VARIANT_A]?.blockIds == listOf(DESKTOP_VARIANT_A_BLOCK) &&
                variants[DESKTOP_VARIANT_B]?.blockIds == listOf(DESKTOP_VARIANT_B_BLOCK) &&
                variants.values.all { it.status == "success" },
            "DESKTOP_VARIANTS_NOT_PRESERVED",
        )

        val citation = assistantBlocks.singleOrNull { it.id == DESKTOP_VARIANT_A_BLOCK }?.details?.citations as? JsonValue.Array
        expect(
            citation?.values?.any { value ->
                val item = value as? JsonValue.Object
                item?.get("title") == JsonValue.text(MEMORY_TITLE) && item["type"] == JsonValue.text("memory") &&
                    item["snippet"] == JsonValue.text(MEMORY_CONTENT)
            } == true,
            "DESKTOP_CITATION_NOT_PRESERVED",
        )
        val userRefs = userMessage.payload.metadata.objectValue("contextSnapshot")?.arrayValue("userRefs")?.values.orEmpty()
        expect(
            userRefs.any { value ->
                val ref = value as? JsonValue.Object
                ref?.get("resourceId") == JsonValue.text(input.memoryResourceId) &&
                    ref["hash"] == JsonValue.text(input.memoryHash) && ref["typeId"] == JsonValue.text("note") &&
                    ref["displayName"] == JsonValue.text(MEMORY_TITLE)
            },
            "DESKTOP_USER_REFERENCE_NOT_PRESERVED",
        )

        val shared = assistantMessage.payload.sharedContext as? JsonValue.Object
        expect(shared?.get("memoryBlockId") == JsonValue.text(DESKTOP_MEMORY_BLOCK), "DESKTOP_SHARED_MEMORY_REFERENCE_MISSING")
        val sharedSource = shared?.arrayValue("memorySources")?.values?.singleOrNull() as? JsonValue.Object
        expect(memorySourceMatches(sharedSource, input), "DESKTOP_SHARED_MEMORY_SOURCE_CHANGED")
        val memoryBlock = assistantBlocks.singleOrNull { it.id == DESKTOP_MEMORY_BLOCK }
        val blockSource = memoryBlock?.details?.toolOutput.arrayValue("sources")?.values?.singleOrNull() as? JsonValue.Object
        expect(
            memoryBlock?.type == "memory" && memoryBlock.status == "success" && memorySourceMatches(blockSource, input),
            "DESKTOP_MEMORY_BLOCK_CHANGED",
        )

        val resource = storage.vfsDatabase().query(
            "SELECT id,hash,data,source_id,source_table FROM resources WHERE id=?",
            listOf(SqlValue.Text(input.memoryResourceId)),
        ) { listOf(it.text(0), it.text(1), it.text(2), it.text(3), it.text(4)) }.singleOrNull()
        expect(
            resource != null && resource[0] == input.memoryResourceId && resource[1] == input.memoryHash &&
                resource[2] == MEMORY_CONTENT && resource[3] == input.memoryNoteId && resource[4] == "notes",
            "DESKTOP_MEMORY_RESOURCE_NOT_VERIFIED",
        )

        val attachmentMeta = userMessage.payload.attachments.arrayValue()?.values?.singleOrNull() as? JsonValue.Object
        expect(
            attachmentMeta?.get("id") == JsonValue.text(input.attachmentId) &&
                attachmentMeta["name"] == JsonValue.text(DESKTOP_ATTACHMENT_NAME) &&
                attachmentMeta["mimeType"] == JsonValue.text("text/plain") &&
                attachmentMeta["status"] == JsonValue.text("ready") && !attachmentMeta.containsKey("resourceId"),
            "DESKTOP_ATTACHMENT_METADATA_CHANGED",
        )
        val row = originalAttachmentRow(storage.chatDatabase(), input)
        expect(
            row.id == input.attachmentId && row.messageId == DESKTOP_USER_ID && row.name == DESKTOP_ATTACHMENT_NAME &&
                row.mimeType == "text/plain" && row.status == "ready" && row.contentHash == input.attachmentHash &&
                row.storagePath == "active/chat_attachments/${input.attachmentId}/${input.attachmentHash}" && row.deletedAt == null,
            "DESKTOP_ATTACHMENT_ROW_CHANGED",
        )
        assertAttachmentBytes(storage, row, DESKTOP_ATTACHMENT_BYTES, input.attachmentHash)
    }

    private fun assertBranchHistory(
        conversation: com.deepstudent.features.chat.api.ChatConversation,
        userId: String,
        assistantId: String,
        attachmentId: String,
    ) {
        expect(
            conversation.messages.size == 2 && conversation.messages.any { it.id == userId && it.role == "user" } &&
                conversation.messages.any { it.id == assistantId && it.role == "assistant" },
            "BRANCH_HISTORY_NOT_COPIED",
        )
        val user = conversation.messages.single { it.id == userId }
        val item = user.payload.attachments.arrayValue()?.values?.singleOrNull() as? JsonValue.Object
        expect(item?.get("id") == JsonValue.text(attachmentId), "BRANCH_MESSAGE_ATTACHMENT_ID_NOT_REMAPPED")
    }

    private suspend fun assertAndroidContinuation(
        storage: com.deepstudent.app.storage.MainStorageResources,
        conversation: com.deepstudent.features.chat.api.ChatConversation,
        input: S328Inputs,
        expectedResourceId: String,
    ) {
        assertDesktopHistory(storage, conversation, input, 4)
        val androidUser = conversation.messages.singleOrNull { message ->
            message.role == "user" && conversation.blocks.any { it.messageId == message.id && it.details.content == ANDROID_QUESTION }
        }
        val androidAssistant = conversation.messages.singleOrNull { message ->
            message.role == "assistant" && conversation.blocks.any { it.messageId == message.id && it.details.content == ANDROID_ANSWER }
        }
        expect(androidUser != null && androidAssistant != null, "ANDROID_MESSAGES_NOT_PERSISTED")
        val user = checkNotNull(androidUser)
        val sentReference = user.payload.attachments.arrayValue()?.values?.singleOrNull() as? JsonValue.Object
        val row = requireAttachment(storage.chatDatabase(), attachmentIdForMessage(storage.chatDatabase(), user.id))
        expect(
            sentReference?.get("resourceId") == JsonValue.text(expectedResourceId) &&
                sentReference["id"] == JsonValue.text(row.id) && sentReference["name"] == JsonValue.text(ANDROID_ATTACHMENT_NAME) &&
                sentReference["storagePath"] == JsonValue.text(row.storagePath.orEmpty()),
            "ANDROID_ATTACHMENT_REFERENCE_CHANGED",
        )
        expect(
            row.messageId == user.id && row.name == ANDROID_ATTACHMENT_NAME && row.mimeType == "text/plain" &&
                row.status == "ready" && row.contentHash == Digests.sha256Hex(ANDROID_ATTACHMENT_BYTES) &&
                row.storagePath == "active/chat_attachments/${row.id}/${row.contentHash}" && row.deletedAt == null,
            "ANDROID_ATTACHMENT_ROW_CHANGED",
        )
        assertAttachmentBytes(storage, row, ANDROID_ATTACHMENT_BYTES, Digests.sha256Hex(ANDROID_ATTACHMENT_BYTES))
    }

    private fun attachmentIdForMessage(database: SqlDatabase, messageId: String): String = database.query(
        "SELECT id FROM chat_v2_attachments WHERE message_id=? AND name=? AND deleted_at IS NULL",
        listOf(SqlValue.Text(messageId), SqlValue.Text(ANDROID_ATTACHMENT_NAME)),
    ) { it.text(0) }.singleOrNull() ?: fail("ANDROID_ATTACHMENT_ROW_MISSING")

    private fun originalAttachmentRow(database: SqlDatabase, input: S328Inputs): AndroidAttachmentRow =
        requireAttachment(database, input.attachmentId)

    private fun requireAttachment(database: SqlDatabase, id: String): AndroidAttachmentRow = database.query(
        "SELECT id,message_id,name,mime_type,size,status,storage_path,content_hash,deleted_at FROM chat_v2_attachments WHERE id=?",
        listOf(SqlValue.Text(id)),
    ) {
        AndroidAttachmentRow(
            it.text(0), it.text(1), it.text(2), it.text(3), it.long(4), it.text(5), it.optionalText(6),
            it.optionalText(7), if (it.isNull(8)) null else it.text(8),
        )
    }.singleOrNull() ?: fail("CHAT_ATTACHMENT_ROW_MISSING")

    private suspend fun assertAttachmentBytes(
        storage: com.deepstudent.app.storage.MainStorageResources,
        row: AndroidAttachmentRow,
        expected: ByteArray,
        expectedHash: String,
    ) {
        val path = ChatAttachmentPath.parse(checkNotNull(row.storagePath))
        val bytes = ChatAttachmentAssetStore(storage.activeRoot).read(path, row.size, row.size)
        expect(bytes.contentEquals(expected) && Digests.sha256Hex(bytes) == expectedHash, "CHAT_ATTACHMENT_BYTES_CHANGED")
    }

    private fun insertLocalRuntimeMarker(database: SqlDatabase, sessionId: String, targetMessageId: String) {
        val now = System.currentTimeMillis()
        val created = Instant.ofEpochMilli(now).toString()
        val delivery = "delivery_s328_android_local"
        database.transaction {
            execute(
                """INSERT INTO chat_v2_goals(session_id,goal_id,objective,status,token_budget,tokens_used,time_used_seconds,
                    continuation_count,created_at_ms,updated_at_ms) VALUES(?,?,?,'active',NULL,0,0,0,?,?)
                """.trimIndent(),
                listOf(
                    SqlValue.Text(sessionId),
                    SqlValue.Text("goal_s328_android_local"),
                    SqlValue.Text(ANDROID_LOCAL_MARKER),
                    SqlValue.Integer(now),
                    SqlValue.Integer(now),
                ),
            )
            execute(
                "INSERT INTO chat_v2_session_state(session_id,input_value,updated_at) VALUES(?,?,?)",
                listOf(SqlValue.Text(sessionId), SqlValue.Text(ANDROID_LOCAL_MARKER), SqlValue.Text(created)),
            )
            execute(
                """INSERT INTO completion_outbox(delivery_id,task_id,run_id,workspace_id,agent_session_id,target_session_id,
                    target_generation,payload_json,state,claim_owner,claim_expiry,attempt_count,created_at)
                    VALUES(?,?,?,?,?,?,?,?,'claimed',?,?,1,?)
                """.trimIndent(),
                listOf(
                    SqlValue.Text(delivery), SqlValue.Text("task_s328_android_local"), SqlValue.Text("run_s328_android_local"),
                    SqlValue.Text("workspace_s328_android_local"), SqlValue.Text(sessionId), SqlValue.Text(sessionId),
                    SqlValue.Text(
                        targetMessageId,
                    ),
                    SqlValue.Text(JsonValue.obj("marker" to JsonValue.text(ANDROID_LOCAL_MARKER)).literal()),
                    SqlValue.Text(
                        ANDROID_LOCAL_MARKER,
                    ),
                    SqlValue.Text(Instant.ofEpochMilli(now + 60_000).toString()), SqlValue.Text(created),
                ),
            )
        }
    }

    private fun assertLocalRuntimeMarker(database: SqlDatabase, sessionId: String) {
        val goal = database.query(
            "SELECT objective,status FROM chat_v2_goals WHERE session_id=? AND goal_id=?",
            listOf(SqlValue.Text(sessionId), SqlValue.Text("goal_s328_android_local")),
        ) { it.text(0) to it.text(1) }.singleOrNull()
        val state = database.query(
            "SELECT input_value FROM chat_v2_session_state WHERE session_id=?",
            listOf(SqlValue.Text(sessionId)),
        ) { it.text(0) }.singleOrNull()
        val outbox = database.query(
            "SELECT state,claim_owner,claim_expiry,payload_json FROM completion_outbox WHERE delivery_id=?",
            listOf(SqlValue.Text("delivery_s328_android_local")),
        ) { listOf(it.text(0), it.text(1), it.text(2), it.text(3)) }.singleOrNull()
        expect(
            goal == (ANDROID_LOCAL_MARKER to "active") && state == ANDROID_LOCAL_MARKER &&
                outbox?.get(0) == "claimed" && outbox[1] == ANDROID_LOCAL_MARKER &&
                outbox[2].isNotBlank() && outbox[3].contains(ANDROID_LOCAL_MARKER),
            "ANDROID_LOCAL_RUNTIME_MARKER_NOT_RETAINED",
        )
    }

    private fun assertNoLocalRuntimeRows(database: SqlDatabase, sessionId: String) {
        val count = database.query(
            """SELECT (SELECT COUNT(*) FROM chat_v2_goals WHERE session_id=?) +
                (SELECT COUNT(*) FROM chat_v2_session_state WHERE session_id=?) +
                (SELECT COUNT(*) FROM completion_outbox WHERE target_session_id=?)
            """.trimIndent(),
            listOf(SqlValue.Text(sessionId), SqlValue.Text(sessionId), SqlValue.Text(sessionId)),
        ) { it.long(0) }.single()
        expect(count == 0L, "DESKTOP_LOCAL_RUNTIME_STATE_CROSSED")
    }

    private fun assertNoLocalRuntimeChanges(database: SqlDatabase, sessionId: String) {
        val capture = SyncCaptureRegistry.load(BundledMigrationSource(context))
        val syncedTables = capture.rowSyncKeys(SharedDatabase.CHAT_V2).keys
        expect(
            listOf("chat_v2_goals", "chat_v2_session_state", "completion_outbox").none(syncedTables::contains),
            "LOCAL_RUNTIME_TABLE_REGISTERED_FOR_SYNC",
        )
        val changes = database.query(
            "SELECT COUNT(*) FROM __change_log WHERE table_name IN (?,?,?) AND record_id IN (?,?)",
            listOf(
                SqlValue.Text("chat_v2_goals"),
                SqlValue.Text("chat_v2_session_state"),
                SqlValue.Text("completion_outbox"),
                SqlValue.Text(sessionId),
                SqlValue.Text("delivery_s328_android_local"),
            ),
        ) { it.long(0) }.single()
        expect(changes == 0L, "LOCAL_RUNTIME_MARKER_ENTERED_SYNC_CHANGELOG")
    }

    private fun expectNoPrivateMarkerInConversation(conversation: com.deepstudent.features.chat.api.ChatConversation) {
        val values = buildList {
            conversation.messages.forEach { message ->
                message.payload.metadata?.let { add(it.literal()) }
                message.payload.attachments?.let { add(it.literal()) }
                message.payload.variants?.let { add(it.literal()) }
                message.payload.sharedContext?.let { add(it.literal()) }
            }
            conversation.blocks.forEach { block ->
                block.details.content?.let(::add)
                block.details.toolInput?.let { add(it.literal()) }
                block.details.toolOutput?.let { add(it.literal()) }
                block.details.citations?.let { add(it.literal()) }
            }
        }
        expect(values.none { ANDROID_LOCAL_MARKER in it }, "LOCAL_RUNTIME_MARKER_ENTERED_SHARED_CONVERSATION")
    }

    private suspend fun synchronize(transfer: com.deepstudent.services.sync.api.SyncTransfer) {
        when (val result = transfer.synchronize()) {
            is SyncResult.Success -> Unit
            is SyncResult.Failure -> fail("SYNC_${result.error.name}")
        }
    }

    private suspend fun expectCompleted(app: DstuApplication, task: com.deepstudent.core.common.id.TaskId) {
        val terminal = withTimeout(120_000) { awaitTerminal(app.runtime(), task) }
        expect(terminal.state == RuntimeState.COMPLETED, "MODEL_GENERATION_DID_NOT_COMPLETE")
    }

    private fun assertRequestContains(body: JsonValue.Object, question: String, attachment: String, code: String) {
        val request = body.literal()
        expect(request.contains(question) && request.contains(attachment), code)
    }

    private suspend fun <T> stage(name: String, block: suspend () -> T): T {
        val correlationId = "s328-${UUID.randomUUID()}"
        val started = SystemClock.elapsedRealtime()
        emit(name, "started", correlationId, 0)
        try {
            val value = block()
            emit(name, "passed", correlationId, SystemClock.elapsedRealtime() - started)
            return value
        } catch (failure: Throwable) {
            val code = (failure as? S328DeviceFailure)?.code ?: "ASSERTION_FAILED"
            emit(name, "failed", correlationId, SystemClock.elapsedRealtime() - started, code)
            throw failure
        }
    }

    private fun emit(stage: String, status: String, correlationId: String, elapsedMs: Long, errorCode: String? = null) {
        val event = JsonValue.Object.Builder().put("owner", TEST_OWNER).put("stage", stage).put("status", status)
            .put("correlationId", correlationId).put("elapsedMs", elapsedMs).apply {
                errorCode?.let { put("errorCode", it) }
            }.build()
        instrumentation.sendStatus(0, Bundle().apply { putString("s328event", event.literal()) })
        val error = errorCode?.let { " errorCode=$it" }.orEmpty()
        Log.i(TAG, "owner=$TEST_OWNER stage=$stage status=$status correlationId=$correlationId elapsedMs=$elapsedMs$error")
    }

    private fun awaitTag(tag: String) {
        compose.waitUntil(60_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun expect(condition: Boolean, code: String) {
        if (!condition) fail(code)
    }

    private fun fail(code: String): Nothing = throw S328DeviceFailure(code)

    private fun JsonValue?.objectValue(key: String): JsonValue.Object? = ((this as? JsonValue.Object)?.get(key) as? JsonValue.Object)

    private fun JsonValue?.arrayValue(key: String): JsonValue.Array? = ((this as? JsonValue.Object)?.get(key) as? JsonValue.Array)

    private fun JsonValue?.arrayValue(): JsonValue.Array? = this as? JsonValue.Array

    private fun com.deepstudent.platform.database.SqlRow.optionalText(index: Int): String? = if (isNull(index)) null else text(index)

    private data class S328Inputs(
        val port: Int,
        val sessionId: String,
        val attachmentId: String,
        val attachmentHash: String,
        val memoryNoteId: String,
        val memoryResourceId: String,
        val memoryHash: String,
    )

    private data class AndroidAttachmentRow(
        val id: String,
        val messageId: String,
        val name: String,
        val mimeType: String,
        val size: Long,
        val status: String,
        val storagePath: String?,
        val contentHash: String?,
        val deletedAt: String?,
    )

    private class S328DeviceFailure(val code: String) : AssertionError(code)

    private fun memorySourceMatches(source: JsonValue.Object?, input: S328Inputs): Boolean {
        val metadata = source?.objectValue("metadata") ?: return false
        return metadata["noteId"] == JsonValue.text(input.memoryNoteId) &&
            metadata["resourceId"] == JsonValue.text(input.memoryResourceId) && metadata["hash"] == JsonValue.text(input.memoryHash)
    }

    private companion object {
        const val TAG = "DstuS328"
        const val TEST_OWNER = "s328-device"
        const val REPOSITORY = "s1-25"
        const val APP_ID = "com.deepstudent.app.s2device"
        const val PUBLIC_FIXTURE_USERNAME = "public-sync-user"
        const val PUBLIC_FIXTURE_PASSWORD = "public-fixture-password"
        const val DESKTOP_SESSION_ID = "sess_s328_desktop"
        const val DESKTOP_TITLE = "S328 Desktop"
        const val DESKTOP_USER_ID = "msg_s328_desktop_user"
        const val DESKTOP_ASSISTANT_ID = "msg_s328_desktop_assistant"
        const val DESKTOP_QUESTION = "s328-desktop-question"
        const val DESKTOP_ATTACHMENT_NAME = "desktop.txt"
        const val DESKTOP_ATTACHMENT_TEXT = "s328-desktop-file!"
        const val DESKTOP_VARIANT_A = "var_s328_desktop_a"
        const val DESKTOP_VARIANT_B = "var_s328_desktop_b"
        const val DESKTOP_VARIANT_A_BLOCK = "blk_s328_desktop_choice_a"
        const val DESKTOP_VARIANT_B_BLOCK = "blk_s328_desktop_choice_b"
        const val DESKTOP_VARIANT_A_TEXT = "s328-choice-a"
        const val DESKTOP_VARIANT_B_TEXT = "s328-choice-b"
        const val DESKTOP_MEMORY_BLOCK = "blk_s328_desktop_memory"
        const val MEMORY_TITLE = "S328 Memory"
        const val MEMORY_CONTENT = "s328-shared-memory"
        const val ANDROID_ATTACHMENT_NAME = "android.txt"
        const val ANDROID_ATTACHMENT_TEXT = "s328-android-file!"
        const val ANDROID_QUESTION = "s328-android-question"
        const val ANDROID_ANSWER = "s328-android-answer"
        const val BRANCH_ANSWER = "s328-branch-answer"
        const val ANDROID_LOCAL_MARKER = "s328-android-local-only"
        val DESKTOP_ATTACHMENT_BYTES = DESKTOP_ATTACHMENT_TEXT.encodeToByteArray()
        val ANDROID_ATTACHMENT_BYTES = ANDROID_ATTACHMENT_TEXT.encodeToByteArray()

        private fun reply(content: String) = s318Sse(
            listOf(
                """{"choices":[{"delta":{"content":"$content"}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
                "[DONE]",
            ),
        )
    }
}
