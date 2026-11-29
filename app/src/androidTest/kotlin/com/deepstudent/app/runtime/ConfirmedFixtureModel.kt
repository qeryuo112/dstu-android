package com.deepstudent.app.runtime

import com.deepstudent.features.chat.api.ChatModelConfirmation
import com.deepstudent.services.providers.api.ProviderSelection

internal fun fixtureModel(endpoint: String, model: String, images: Boolean = false, audio: Boolean = false) =
    ChatModelConfirmation(endpoint, model, 32_768, images, audio)

internal fun fixtureModel(target: ProviderSelection, images: Boolean = false, audio: Boolean = false) =
    fixtureModel(target.vendor.baseUrl, target.profile.model, images, audio)
