package com.deepstudent.services.providers.data

import com.deepstudent.platform.network.NetworkError
import com.deepstudent.platform.network.NetworkException
import com.deepstudent.services.providers.api.ProviderFailureCode

/** The transport reports peer truncation as an SSE end, not an exception inferred from HTTP status. */
internal fun NetworkException.providerSseFailureCode(): ProviderFailureCode = when (error) {
    NetworkError.PROXY_AUTHENTICATION -> ProviderFailureCode.PROXY_AUTHENTICATION

    NetworkError.RESPONSE_TOO_LARGE,
    NetworkError.SSE_INVALID_CONTENT_TYPE,
    NetworkError.SSE_TOO_LARGE,
    NetworkError.SSE_INVALID_UTF8,
    -> ProviderFailureCode.PROVIDER_ERROR

    else -> ProviderFailureCode.NETWORK
}
