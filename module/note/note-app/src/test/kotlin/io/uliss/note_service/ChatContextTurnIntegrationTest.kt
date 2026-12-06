package io.uliss.note_service

import io.uliss.featureflags.FeatureFlagKeys
import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.dto.internal.WebSearchSource
import io.uliss.note_service.model.ChatEntity
import io.uliss.note_service.model.ChatMessageEntity
import io.uliss.note_service.model.ChatMessageRole
import io.uliss.note_service.model.ChatMessageStatus
import io.uliss.note_service.model.ChatNoteEntity
import io.uliss.note_service.model.ChatNoteId
import io.uliss.note_service.model.NoteEntity
import io.uliss.note_service.model.NoteSource
import io.uliss.note_service.model.NoteStatus
import io.uliss.note_service.repository.ChatMessageRepository
import io.uliss.note_service.repository.ChatNoteRepository
import io.uliss.note_service.repository.ChatRepository
import io.uliss.note_service.repository.ChatTurnStore
import io.uliss.note_service.repository.NoteRepository
import io.uliss.note_service.service.tool.WebSearchTool
import io.uliss.note_service.util.ChatPrompts
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AbstractMessage
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import reactor.core.publisher.Flux
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ChatContextTurnIntegrationTest : NoteIntegrationTest() {

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var chatRepository: ChatRepository

    @Autowired
    lateinit var chatMessageRepository: ChatMessageRepository

    @Autowired
    lateinit var chatNoteRepository: ChatNoteRepository

    @Autowired
    lateinit var noteRepository: NoteRepository

    @Autowired
    lateinit var chatTurnStore: ChatTurnStore

    private val requestSpec = Mockito.mock(ChatClient.ChatClientRequestSpec::class.java)
    private val sentMessages = mutableListOf<List<Message>>()

    private fun provider(vararg replies: Flux<ChatResponse>) {
        val streamResponseSpec = Mockito.mock(ChatClient.StreamResponseSpec::class.java)
        Mockito.`when`(chatClient.prompt()).thenReturn(requestSpec)
        Mockito.`when`(requestSpec.system(ChatPrompts.CHAT_SYSTEM_PROMPT)).thenReturn(requestSpec)
        Mockito.`when`(requestSpec.system(ChatPrompts.CHAT_SYSTEM_PROMPT_WITH_WEB)).thenReturn(requestSpec)
        Mockito.`when`(requestSpec.messages(anyValue<List<Message>>())).thenAnswer {
            sentMessages += it.getArgument<List<Message>>(0)
            requestSpec
        }
        Mockito.`when`(requestSpec.options(anyValue<OpenAiResponsesChatOptions.Builder>())).thenReturn(requestSpec)
        Mockito.`when`(requestSpec.tools(anyValue<Any>())).thenReturn(requestSpec)
        Mockito.`when`(requestSpec.tools(anyValue<Any>(), anyValue<Any>())).thenReturn(requestSpec)
        Mockito.`when`(requestSpec.stream()).thenReturn(streamResponseSpec)
        Mockito.`when`(streamResponseSpec.chatResponse()).thenReturn(replies.first(), *replies.drop(1).toTypedArray())
    }

    private fun text(vararg chunks: String): Flux<ChatResponse> =
        Flux.fromArray(chunks).map { ChatResponse(listOf(Generation(AssistantMessage(it)))) }

    private fun send(userId: UUID, chatId: UUID, content: String, webSearchRequested: Boolean = false) {
        mockMvc.post("/note/chats/$chatId/messages") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", UUID.randomUUID())
            contentType = MediaType.APPLICATION_JSON
            this.content = """{"content":"$content","webSearchRequested":$webSearchRequested}"""
        }.asyncDispatch()
    }

    @Test
    fun `a summarized chat sends its notes, the overlap through the boundary and the tail instead of its history`() {
        val userId = UUID.randomUUID()
        val chat = chatRepository.save(ChatEntity(userId, "Bowie"))
        val early = (1..8).map { message(chat, if (it % 2 == 1) ChatMessageRole.USER else ChatMessageRole.ASSISTANT, "early $it") }
        val tail = message(chat, ChatMessageRole.USER, "after the note")
        linkNote(chat, "Bowie", "Loves Low.", early.last().id, main = true)
        linkNote(chat, "Blackstar", "The last album.", early.last().id)
        provider(text("Answer"))

        send(userId, chat.id, "Tell me more")

        val messages = sentMessages.single()
        val notes = assertIs<SystemMessage>(messages.first()).text.orEmpty()
        assertTrue(notes.contains("Loves Low.") && notes.contains("The last album."))
        assertTrue(notes.indexOf("Bowie") < notes.indexOf("Blackstar"))
        assertEquals(
            (early.drop(2).map { it.content } + tail.content + "Tell me more"),
            messages.drop(1).map { (it as AbstractMessage).text },
        )
    }

    @Test
    fun `a chat whose main note is gone sends its whole history without notes`() {
        val userId = UUID.randomUUID()
        val chat = chatRepository.save(ChatEntity(userId, "Deleted"))
        val early = (1..8).map { message(chat, ChatMessageRole.USER, "early $it") }
        linkNote(chat, "Branch", "A branch.", early.last().id)
        provider(text("Answer"))

        send(userId, chat.id, "Tell me more")

        val messages = sentMessages.single()
        assertTrue(messages.none { it is SystemMessage })
        assertEquals(early.map { it.content } + "Tell me more", messages.map { (it as AbstractMessage).text })
    }

    @Test
    fun `a follow up uses saved web evidence from its own history without exposing it in chat history`() {
        val userId = UUID.randomUUID()
        featureFlags.enableFor(FeatureFlagKeys.CHAT_WEB_SEARCH, userId.toString())
        val chat = chatRepository.save(ChatEntity(userId, "Satori"))
        val otherChat = chatRepository.save(ChatEntity(userId, "Different chat"))
        val evidence = WebSearchEvidence(
            "The original publisher was Atlantic.",
            listOf(WebSearchSource("Album catalog", "https://catalog.example/satori")),
            Instant.EPOCH,
        )
        Mockito.`when`(openAiWebSearch.find("Satori original publisher")).thenReturn(evidence)
        provider(
            Flux.defer {
                val webTool = Mockito.mockingDetails(requestSpec).invocations.last { it.method.name == "tools" }
                    .arguments.filterIsInstance<WebSearchTool>().single()
                webTool.searchWeb("Satori original publisher")
                text("I found a source for the album [1][web-source-1].")
            },
            text("Atlantic."),
            text("A different answer."),
            text("After summarizing."),
        )

        send(userId, chat.id, "Find the record label.", webSearchRequested = true)
        val firstReply = chatMessageRepository.findByChatIdOrderByCreatedAtAscIdAsc(chat.id).last()
        val firstTurnId = requireNotNull(firstReply.turnId)
        assertFalse(firstReply.content.contains(evidence.text))
        assertTrue(firstReply.content.contains("[1](<https://catalog.example/satori>)"))
        send(userId, chat.id, "Which label was it?")
        val prompt = sentMessages[1].map(Message::getText)
        assertTrue(prompt[1].orEmpty().contains(evidence.text))
        assertTrue(prompt.none { "https://catalog.example/satori" in it.orEmpty() || "[web-source-1]" in it.orEmpty() })
        val secondReply = chatMessageRepository.findByChatIdOrderByCreatedAtAscIdAsc(chat.id).last()
        assertEquals("Atlantic.", secondReply.content)

        send(userId, otherChat.id, "What is the label?")
        val filler = (1..8).map { message(chat, ChatMessageRole.USER, "Later message $it") }
        linkNote(chat, "Main", "Summary body.", filler.last().id, main = true)
        send(userId, chat.id, "What next?")

        assertTrue(sentMessages.drop(2).flatten().none { it.text.orEmpty().contains(evidence.text) })
        val savedEvidence = requireNotNull(chatTurnStore.findWebContexts(userId, chat.id, setOf(firstTurnId))[firstTurnId])
        assertEquals(evidence.text, savedEvidence.text)
        assertEquals(listOf(WebSearchSource("Album catalog", excerpt = evidence.text)), savedEvidence.sources)
        assertTrue(chatTurnStore.findWebContexts(UUID.randomUUID(), chat.id, setOf(firstTurnId)).isEmpty())
        Mockito.verify(openAiWebSearch).find("Satori original publisher")
    }

    @Test
    fun `web search is registered for a targeted user or an opted-in message`() {
        val enabledUser = UUID.randomUUID()
        val otherUser = UUID.randomUUID()
        featureFlags.enableFor(FeatureFlagKeys.CHAT_WEB_SEARCH, enabledUser.toString())
        val enabledChat = chatRepository.save(ChatEntity(enabledUser, "Targeted"))
        val otherChat = chatRepository.save(ChatEntity(otherUser, "Default"))
        provider(text("First answer"), text("Second answer"), text("Third answer"), text("Fourth answer"))

        fun hasWebTool(): Boolean = Mockito.mockingDetails(requestSpec).invocations.last { it.method.name == "tools" }
            .arguments.any { it is WebSearchTool }

        send(enabledUser, enabledChat.id, "Check a public fact", webSearchRequested = true)
        assertTrue(hasWebTool())
        send(enabledUser, enabledChat.id, "Check another public fact")
        assertTrue(hasWebTool())
        send(otherUser, otherChat.id, "Check a public fact", webSearchRequested = true)
        assertTrue(hasWebTool())
        send(otherUser, otherChat.id, "Check another public fact")
        assertFalse(hasWebTool())
        Mockito.verifyNoInteractions(openAiWebSearch)
    }

    @Test
    fun `a retry after a summary covered the failed reply sends the notes and keeps the question`() {
        val userId = UUID.randomUUID()
        val chat = chatRepository.save(ChatEntity(userId, "Retry"))
        provider(Flux.error(IllegalStateException("provider down")), text("Answer"))
        send(userId, chat.id, "Question")
        val failed = chatMessageRepository.findByChatIdOrderByCreatedAtAscIdAsc(chat.id).last()
        linkNote(chat, "Main", "Main body.", failed.id, main = true)

        mockMvc.post("/note/chats/${chat.id}/turns/${failed.turnId}/retry") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            param("messageId", failed.id.toString())
        }.asyncDispatch()

        val messages = sentMessages.last()
        assertTrue(assertIs<SystemMessage>(messages.first()).text.orEmpty().contains("Main body."))
        assertEquals(listOf("Question"), messages.drop(1).map { (it as AbstractMessage).text })
    }

    private fun message(chat: ChatEntity, role: ChatMessageRole, content: String): ChatMessageEntity =
        chatMessageRepository.save(ChatMessageEntity(chat.id, role, content, ChatMessageStatus.COMPLETE))

    private fun linkNote(chat: ChatEntity, title: String, content: String, throughMessageId: UUID, main: Boolean = false) {
        val note = noteRepository.save(NoteEntity(chat.userId, content, NoteSource.CHAT_SUMMARY, NoteStatus.READY, title))
        chatNoteRepository.save(ChatNoteEntity(ChatNoteId(chat.id, note.id), chat.userId, throughMessageId, main))
    }
}
