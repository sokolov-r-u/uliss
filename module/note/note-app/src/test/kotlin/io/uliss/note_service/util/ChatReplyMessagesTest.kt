package io.uliss.note_service.util

import io.uliss.note_service.dto.internal.ChatContextNote
import io.uliss.note_service.dto.internal.UserBackground
import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.dto.internal.WebSearchSource
import io.uliss.note_service.model.ChatMessageEntity
import io.uliss.note_service.model.ChatMessageRole
import io.uliss.note_service.model.ChatMessageStatus
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.MessageType
import java.time.Instant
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

    @Test
    fun `legacy evidence hides source URLs while user markdown stays intact`() {
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val userText = "See [1](<https://user.example/>)"
        val source = "https://source.example/"
        val claim = "Shore published it in 1971."
        val oldCitation = "[source]($source)"
        val evidence = WebSearchEvidence(
            "$claim $oldCitation", listOf(WebSearchSource("Catalog", source, oldCitation)), Instant.EPOCH,
        )
        val messages = ChatPrompts.replyMessages(null, null, listOf(
            ChatMessageEntity(chatId, ChatMessageRole.USER, userText, ChatMessageStatus.COMPLETE, turnId),
            ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "Published in 1971 [1](<$source>).", ChatMessageStatus.COMPLETE, turnId),
        ), mapOf(turnId to evidence))

        assertEquals(userText, messages[0].text)
        assertTrue(messages[1].text.orEmpty().startsWith("<web_evidence>\n"))
        assertTrue(claim in messages[1].text.orEmpty())
        assertTrue(messages.drop(1).none { source in it.text.orEmpty() || "[web-source-1]" in it.text.orEmpty() })
    }
}
