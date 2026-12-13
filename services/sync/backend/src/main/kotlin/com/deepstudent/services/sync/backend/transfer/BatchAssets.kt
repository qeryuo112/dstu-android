package com.deepstudent.services.sync.backend.transfer

import com.deepstudent.core.common.json.JsonValue

/** Optional per-batch asset work, kept behind the sync layer's narrow generic boundary. */
interface BatchAssets {
    suspend fun beforeApply(changes: List<JsonValue.Object>, correlationId: String)
    suspend fun beforePublish(changes: List<JsonValue.Object>, correlationId: String)
}

object NoBatchAssets : BatchAssets {
    override suspend fun beforeApply(changes: List<JsonValue.Object>, correlationId: String) = Unit
    override suspend fun beforePublish(changes: List<JsonValue.Object>, correlationId: String) = Unit
}
