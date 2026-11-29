package com.deepstudent.features.chat.backend.context

object ChatStablePrompt {
    val default: String by lazy {
        checkNotNull(ChatStablePrompt::class.java.getResourceAsStream("/chat/s312-stable-system.txt")).use {
            it.readBytes().decodeToString()
        }
    }
}
