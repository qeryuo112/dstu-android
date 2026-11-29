package com.deepstudent.app.runtime.attachments

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.runtime.fixtureModel
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatStreamPhase
import com.deepstudent.features.chat.api.ChatTurnContract
import com.deepstudent.features.workspace.api.OpenPanel
import com.deepstudent.features.workspace.api.WorkspacePanelKeys
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class S313ApplicationAttachmentDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = DstuApplication.from(instrumentation.targetContext)

    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", instrumentation.targetContext.packageName)
    }

    @Test fun realDraftSendsTextPdfPngAndWavAndStoresHashReferences(): Unit = runBlocking {
        withPeer { peer ->
            val panel = app.workspace().workspace.open(OpenPanel(WorkspacePanelKeys.Chat)).id
            val drafts = app.workspace().chatDrafts(panel)
            val draft = drafts.load().copy(
                endpoint = peer.url("/v1/chat/completions").toString(),
                prompt = "附件测试",
                model = "fixture-chat",
                attachments = emptyList(),
            )
            drafts.save(draft)
            val media = listOf(
                Fixture("notes.txt", "text/plain", "合成笔记".encodeToByteArray()),
                Fixture("pages.pdf", "application/pdf", fixture("bug_420508260.pdf")),
                Fixture("image.png", "image/png", PNG),
                Fixture("audio.wav", "audio/wav", WAV),
            )
            for (source in media) {
                drafts.attach(
                    StreamAttachmentRequest(source.name, source.type, source.bytes.size.toLong()),
                    source.bytes.inputStream(),
                )
            }
            val savedDraft = drafts.load()
            assertEquals(media.size, savedDraft.attachments.size)
            val task = drafts.submit(
                savedDraft.copy(
                    images = true,
                    audio = true,
                    confirmation = fixtureModel(savedDraft.endpoint, savedDraft.model, images = true, audio = true),
                ),
            )
            assertEquals(ChatStreamPhase.Completed, terminal(task))
            val request = checkNotNull(peer.takeRequest(5, TimeUnit.SECONDS))
            val wire = JsonValue.parseObject(request.body.readUtf8())
            val user = ((wire["messages"] as JsonValue.Array).values.last() as JsonValue.Object)["content"] as JsonValue.Array
            val all = user.values.map { it as JsonValue.Object }
            assertEquals(listOf("text", "image_url", "input_audio"), all.map { (it["type"] as JsonValue.Text).value })
            val text = (all[0]["text"] as JsonValue.Text).value
            assertTrue(text.indexOf("合成笔记") in 0 until text.indexOf("What is 我的 favorite 食物?"))
            val storage = app.storage()
            val chat = checkNotNull(storage.chatRepository.load(ChatTurnContract.sessionId(task)))
            val row = chat.messages.single { it.role == "user" }
            val hashes = storage.chatDatabase().query(
                "SELECT content_hash,storage_path FROM chat_v2_attachments WHERE message_id=? ORDER BY rowid",
                listOf(SqlValue.Text(row.id)),
            ) { it.text(0) to it.text(1) }
            assertEquals(savedDraft.attachments.map { it.sha256 }, hashes.map { it.first })
            assertTrue(hashes.all { it.second.startsWith("active/chat_attachments/") })
            assertNotNull(row.payload.attachments)
            savedDraft.attachments.zip(media).forEach { (ref, source) ->
                assertArrayEquals(source.bytes, checkNotNull(storage.attachments.get(ref.attachmentId)).bytes)
            }
        }
    }

    @Test fun corruptResourceRejectsBeforeNetworkAndKeepsOriginalDraft(): Unit = runBlocking {
        withPeer { peer ->
            val panel = app.workspace().workspace.open(OpenPanel(WorkspacePanelKeys.Chat)).id
            val drafts = app.workspace().chatDrafts(panel)
            val draft = drafts.load().copy(
                endpoint = peer.url("/v1/chat/completions").toString(),
                prompt = "保留草稿",
                model = "fixture-chat",
                images = true,
                attachments = emptyList(),
            )
            drafts.save(draft)
            val malformed = "not an image".encodeToByteArray()
            drafts.attach(StreamAttachmentRequest("bad.png", "image/png", malformed.size.toLong()), malformed.inputStream())
            val stored = drafts.load()
            val held = stored.copy(confirmation = fixtureModel(stored.endpoint, stored.model, images = stored.images, audio = stored.audio))
            drafts.save(held)
            val task = drafts.submit(held)
            assertEquals(ChatStreamPhase.Failed, terminal(task))
            assertEquals(0, peer.requestCount)
            assertEquals(held, drafts.load())
            assertArrayEquals(malformed, checkNotNull(app.storage().attachments.get(held.attachments.single().attachmentId)).bytes)
        }
    }

    @Test fun cancellingAnAttachedSendKeepsThePersistedDraftAndItsSource(): Unit = runBlocking {
        MockWebServer().use { peer ->
            peer.start(InetAddress.getByName("127.0.0.1"), 0)
            peer.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
            val panel = app.workspace().workspace.open(OpenPanel(WorkspacePanelKeys.Chat)).id
            val drafts = app.workspace().chatDrafts(panel)
            drafts.save(com.deepstudent.features.chat.api.ChatDraft(peer.url("/v1/chat/completions").toString(), "取消保留", "fixture-chat"))
            val data = "source remains after cancellation".encodeToByteArray()
            val stored = drafts.attach(StreamAttachmentRequest("cancel.txt", "text/plain", data.size.toLong()), data.inputStream())
            val held = stored.copy(confirmation = fixtureModel(stored.endpoint, stored.model, images = stored.images, audio = stored.audio))
            drafts.save(held)
            val task = drafts.submit(held)
            assertNotNull(peer.takeRequest(10, TimeUnit.SECONDS))
            app.runtime().chatStreams.cancel(task)
            assertEquals(ChatStreamPhase.Cancelled, terminal(task))
            assertEquals(1, peer.requestCount)
            assertEquals(held, app.workspace().chatDrafts(panel).load())
            assertArrayEquals(data, checkNotNull(app.storage().attachments.get(held.attachments.single().attachmentId)).bytes)
        }
    }

    @Test fun oversizedAttachmentCannotSendAndTheDraftRemainsReusable(): Unit = runBlocking {
        withPeer { peer ->
            val panel = app.workspace().workspace.open(OpenPanel(WorkspacePanelKeys.Chat)).id
            val drafts = app.workspace().chatDrafts(panel)
            drafts.save(com.deepstudent.features.chat.api.ChatDraft(peer.url("/v1/chat/completions").toString(), "超限保留", "fixture-chat"))
            val size = 20 * 1024 * 1024 + 1
            val input = ByteArray(size) { 'a'.code.toByte() }
            val stored = drafts.attach(StreamAttachmentRequest("oversize.txt", "text/plain", size.toLong()), input.inputStream())
            val held = stored.copy(confirmation = fixtureModel(stored.endpoint, stored.model, images = stored.images, audio = stored.audio))
            drafts.save(held)
            val task = drafts.submit(held)
            assertEquals(ChatStreamPhase.Failed, terminal(task))
            assertEquals(0, peer.requestCount)
            assertEquals(held, drafts.load())
            val resource = checkNotNull(app.storage().attachments.resolve(held.attachments.single().resourceId))
            assertEquals(size.toLong(), resource.size)
            assertEquals(held.attachments.single().sha256, resource.sha256)
            assertEquals(com.deepstudent.services.resources.api.AttachmentVerification.VALID, app.storage().attachments.verify(resource.id))
        }
    }

    private suspend fun terminal(task: com.deepstudent.core.common.id.TaskId) = withTimeout(20_000) {
        app.runtime().chatStreams.observe(task).first { it.phase != ChatStreamPhase.Running }.phase
    }

    private suspend fun withPeer(block: suspend (MockWebServer) -> Unit) {
        MockWebServer().use { peer ->
            peer.start(InetAddress.getByName("127.0.0.1"), 0)
            peer.enqueue(
                MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ack\"}}]}\n\ndata: [DONE]\n\n"),
            )
            block(peer)
        }
    }

    private fun fixture(name: String) = instrumentation.context.assets.open(name).use { it.readBytes() }

    private data class Fixture(val name: String, val type: String, val bytes: ByteArray)

    private companion object {
        val PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jSxQAAAAASUVORK5CYII=",
        )
        val WAV = java.util.Base64.getDecoder().decode("UklGRiYAAABXQVZFZm10IBAAAAABAAEAQB8AAEAfAAABAAgAZGF0YQIAAAAAgA==")
    }
}
