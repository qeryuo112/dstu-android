package com.deepstudent.app.runtime

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.backend.attachment.BoundedAttachmentReader
import com.deepstudent.features.chat.backend.attachment.ChatAttachmentRef
import com.deepstudent.features.chat.backend.attachment.DeepSeekDocumentUploader
import com.deepstudent.features.chat.backend.attachment.DeepSeekFilesTransport
import com.deepstudent.features.chat.backend.attachment.DeepSeekUploadTarget
import com.deepstudent.platform.network.HttpLimits
import com.deepstudent.platform.network.NetworkHeader
import com.deepstudent.platform.network.NetworkRequest
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStorage
import com.deepstudent.services.resources.api.AttachmentTimes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class S313AttachmentUploadLoopbackTest {
    private val pdf = "%PDF-1.4\nsynthetic document\n%%EOF".encodeToByteArray()
    private val ref = ChatAttachmentRef("att-fixture", Digests.sha256Hex(pdf), "lesson.pdf")
    private val reader = BoundedAttachmentReader { id, _, sink ->
        check(id == ref.durableId)
        sink.write(pdf)
        AttachmentMetadata(
            id,
            ResourceId.parse("res_fixture"),
            ref.fileName,
            "application/pdf",
            AttachmentStorage(pdf.size.toLong(), ref.sha256, null),
            AttachmentTimes("t", "t", null),
        )
    }

    @Test
    fun uploadPostsMultipartBytesOnlyToTheControlledPeer(): Unit = runBlocking {
        ProviderReplayPeer(ProviderReplayReply(200, "application/json", """{"id":"file-api-fixture"}""")).use { peer ->
            ProviderReplayNetwork(DeepSeekDocumentUploader.OFFICIAL_FILES_ENDPOINT, peer, OkHttpNetworkTransport()).use { network ->
                val result = DeepSeekDocumentUploader(reader, transport(network)).uploadAll(plan())
                    as DeepSeekDocumentUploader.UploadBatch.Completed
                assertEquals(mapOf(ref.durableId to "file-api-fixture"), result.providerFileIds)
                assertEquals(1, network.requests)
                assertMultipart(peer.captured())
            }
        }
    }

    @Test fun officialTransportUsesConfirmedCredentialAndTheExactUploadOrigin(): Unit = runBlocking {
        ProviderReplayPeer(ProviderReplayReply(200, "application/json", """{"id":"file-api-production"}""")).use { peer ->
            val endpoint = DeepSeekDocumentUploader.OFFICIAL_FILES_ENDPOINT
            ProviderReplayNetwork(endpoint, peer, OkHttpNetworkTransport()).use { network ->
                val service = MainDeepSeekFiles(network) { reference ->
                    assertEquals("provider.chat.s313-fixture", reference.key)
                    com.deepstudent.services.providers.api.ProviderResult.Success(
                        com.deepstudent.services.providers.api.ProviderCredential.takeOwnership("synthetic-s313-token".encodeToByteArray()),
                    )
                }
                val request = plan()
                val result = service.uploader(reader, officialRoute()).uploadAll(request) as DeepSeekDocumentUploader.UploadBatch.Completed
                assertEquals(mapOf(ref.durableId to "file-api-production"), result.providerFileIds)
                val capture = peer.captured()
                assertEquals("Bearer synthetic-s313-token", capture.headers["authorization"])
                assertMultipart(capture)
                assertEquals(1, network.requests)
            }
        }
    }

    private fun officialRoute(): com.deepstudent.services.providers.api.ResolvedProviderConfig {
        val reference = com.deepstudent.services.providers.api.CredentialReference("provider.chat.s313-fixture")
        val vendor = com.deepstudent.services.providers.api.VendorConfig(
            com.deepstudent.services.providers.api.VendorIdentity("s313-deepseek", "deepseek"),
            com.deepstudent.services.providers.api.VendorConnection(
                "https://api.deepseek.com",
                com.deepstudent.services.providers.api.AuthMode.BEARER_API_KEY,
                reference,
            ),
            com.deepstudent.services.providers.api.VendorProtocolDefaults(
                ProviderProtocol.OPENAI_RESPONSES,
                supportsOpenaiResponses = true,
            ),
        )
        val selection = com.deepstudent.services.providers.api.ProviderSelection(
            vendor,
            com.deepstudent.services.providers.api.ModelProfile("cfg-1", vendor.id, "deepseek-flash"),
            explicitProtocol = ProviderProtocol.OPENAI_RESPONSES,
        )
        val result = com.deepstudent.services.providers.backend.ProviderConfigResolver().resolve(selection)
        return (result as com.deepstudent.services.providers.api.ProviderResult.Success).value
    }

    private fun plan(): DeepSeekDocumentUploader.Plan {
        val target = DeepSeekUploadTarget("https://api.deepseek.com", "deepseek-flash", ProviderProtocol.OPENAI_RESPONSES, "cfg-1", true)
        return DeepSeekDocumentUploader.Plan(target, listOf(ref), expiresAfterSeconds = 600)
    }

    private fun transport(network: ProviderReplayNetwork) = DeepSeekFilesTransport { _, endpoint, body ->
        val request = NetworkRequest(endpoint, "POST", listOf(NetworkHeader("Content-Type", body.contentType)), body.bytes)
        val response = network.execute(request, HttpLimits(maxResponseBytes = 4_096))
        assertEquals(200, response.head.statusCode)
        (JsonValue.parseObject(response.body.decodeToString())["id"] as JsonValue.Text).value
    }

    private fun assertMultipart(request: ProviderReplayCapture) {
        assertEquals("POST", request.method)
        assertEquals("/files", request.path)
        val boundary = request.headers.getValue("content-type").substringAfter("boundary=")
        assertTrue(request.body.startsWith("--$boundary\r\n"))
        assertTrue(request.body.endsWith("--$boundary--\r\n"))
        assertTrue(request.body.contains("rich_layout_recognition"))
        assertTrue(request.body.contains("filename=\"lesson.pdf\""))
        assertTrue(request.body.contains("expires_after[seconds]\"\r\n\r\n600"))
        assertTrue(request.body.contains(pdf.decodeToString()))
    }
}
