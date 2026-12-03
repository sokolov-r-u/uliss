package io.uliss.note_service.util

import io.uliss.note_service.dto.internal.ChatContextNote
import io.uliss.note_service.dto.internal.UserBackground
import io.uliss.note_service.model.ChatMessageEntity
import io.uliss.note_service.model.ChatMessageRole
import io.uliss.note_service.model.ChatMessageStatus
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.MessageType
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatReplyMessagesTest {
    @Test
    fun `background and notes precede the supplied history and empty failed replies are omitted`() {
        val chatId = UUID.randomUUID()
        val messages = ChatPrompts.replyMessages(
            UserBackground(profile = "Profile fact", about = null),
            listOf(ChatContextNote(UUID.randomUUID(), "Context note", "Note fact", main = true)),
            listOf(
                ChatMessageEntity(chatId, ChatMessageRole.USER, "First question", ChatMessageStatus.COMPLETE),
                ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "", ChatMessageStatus.FAILED),
                ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "A reply", ChatMessageStatus.COMPLETE),
                ChatMessageEntity(chatId, ChatMessageRole.USER, "Current question", ChatMessageStatus.COMPLETE),
            ),
        )

        assertEquals(
            listOf(MessageType.SYSTEM, MessageType.SYSTEM, MessageType.USER, MessageType.ASSISTANT, MessageType.USER),
            messages.map { it.messageType },
        )
        assertTrue(messages[0].text.orEmpty().contains("Profile fact"))
        assertTrue(messages[1].text.orEmpty().contains("Note fact"))
        assertEquals(listOf("First question", "A reply", "Current question"), messages.drop(2).map { it.text })
    }
}
