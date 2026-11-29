package com.deepstudent.app.runtime

import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.backend.attachment.BoundedAttachmentReader
import com.deepstudent.features.chat.backend.attachment.DeepSeekDocumentUploader
import com.deepstudent.features.chat.backend.attachment.DeepSeekFilesGate
import com.deepstudent.features.chat.backend.attachment.DeepSeekFilesTransportException
import com.deepstudent.platform.network.HttpLimits
import com.deepstudent.platform.network.NetworkHeader
import com.deepstudent.platform.network.NetworkRequest
import com.deepstudent.platform.network.NetworkTransport
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.ProviderCredentialStore
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ResolvedProviderConfig
import kotlinx.coroutines.CancellationException

internal class MainDeepSeekFiles(private val network: NetworkTransport, private val credentials: ProviderCredentialStore) {
    fun uploader(reader: BoundedAttachmentReader, resolved: ResolvedProviderConfig): DeepSeekDocumentUploader =
        DeepSeekDocumentUploader(reader, { _, endpoint, multipart ->
            check(endpoint == DeepSeekDocumentUploader.OFFICIAL_FILES_ENDPOINT)
            val authorization = authorization(resolved)
            val result = network.execute(
                NetworkRequest(
                    endpoint,
                    "POST",
                    listOf(authorization, NetworkHeader("Content-Type", multipart.contentType)),
                    multipart.bytes,
                ),
                HttpLimits(maxResponseBytes = 4_096),
            )
            if (result.head.statusCode !in 200..299) reject(DeepSeekFilesGate.CODE_UPLOAD_FAILED)
            val body = runCatching { JsonValue.parseObject(result.body.decodeToString()) }.getOrNull()
            (body?.get("id") as? JsonValue.Text)?.value ?: reject(DeepSeekFilesGate.CODE_BAD_RESPONSE)
        }, AndroidOperationLogger)

    private suspend fun authorization(resolved: ResolvedProviderConfig): NetworkHeader {
        if (resolved.authMode != AuthMode.BEARER_API_KEY) reject(DeepSeekFilesGate.CODE_UPLOAD_FAILED)
        val reference = resolved.credential ?: reject(DeepSeekFilesGate.CODE_UPLOAD_FAILED)
        val secret = when (val read = credentials.read(reference)) {
            is ProviderResult.Success -> read.value
            is ProviderResult.Failure -> reject(DeepSeekFilesGate.CODE_UPLOAD_FAILED)
            ProviderResult.Cancelled -> throw CancellationException("deepseek credential read cancelled")
        }
        return try {
            secret.use(::bearerHeader)
        } finally {
            secret.close()
        }
    }

    private fun bearerHeader(bytes: ByteArray): NetworkHeader {
        val token = bytes.decodeToString()
        if (token.isEmpty() || token.any { it !in '!'..'~' }) reject(DeepSeekFilesGate.CODE_UPLOAD_FAILED)
        return NetworkHeader("Authorization", "Bearer $token")
    }

    private fun reject(code: String): Nothing = throw DeepSeekFilesTransportException(code, "deepseek attachment upload failed")
}
