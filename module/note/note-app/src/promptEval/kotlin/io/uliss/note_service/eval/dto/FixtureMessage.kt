package io.uliss.note_service.eval.dto

import io.uliss.note_service.model.ChatMessageEntity
import io.uliss.note_service.model.ChatMessageRole
import io.uliss.note_service.model.ChatMessageStatus
import java.util.UUID

data class FixtureMessage(val role: ChatMessageRole, val text: String) {
    fun message(chatId: UUID, turnId: UUID? = null) =
        ChatMessageEntity(chatId, role, text, ChatMessageStatus.COMPLETE, turnId).apply { id = UUID.randomUUID() }
}
