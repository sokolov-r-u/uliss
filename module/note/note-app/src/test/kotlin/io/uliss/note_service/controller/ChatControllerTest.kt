package io.uliss.note_service.controller

import io.uliss.exception.common.BadRequestException
import io.uliss.exception.common.InternalException
import io.uliss.exception.common.NotFoundException
import io.uliss.exception.handler.GlobalExceptionHandler
import io.uliss.note_service.anyValue
import io.uliss.note_service.dto.internal.AssistantActivity
import io.uliss.note_service.dto.internal.AssistantStreamEvent
import io.uliss.note_service.dto.internal.ChatMessageCursorPage
import io.uliss.note_service.dto.internal.ChatWithNoteCount
import io.uliss.note_service.dto.internal.KeysetPage
import io.uliss.note_service.dto.internal.ListCursor
import io.uliss.note_service.exception.ChatTurnAlreadyGeneratingException
import io.uliss.note_service.exception.IdempotencyKeyReusedException
import io.uliss.note_service.model.ChatEntity
import io.uliss.note_service.model.ChatMessageEntity
import io.uliss.note_service.model.ChatMessageRole
import io.uliss.note_service.model.ChatMessageStatus
import io.uliss.note_service.model.NoteEntity
import io.uliss.note_service.model.NoteSource
import io.uliss.note_service.model.NoteStatus
import io.uliss.note_service.model.SummaryMode
import io.uliss.note_service.model.projection.CurrentChatSummary
import io.uliss.note_service.model.projection.ChatTurnStatus
import io.uliss.note_service.service.facade.ChatFacade
import io.uliss.note_service.service.output.AssistantReplyStream
import io.uliss.security.config.CorsProperties
import io.uliss.security.config.OnboardingGuardConfig
import io.uliss.security.config.SecurityConfig
import io.uliss.security.config.WebMvcPathPrefixConfig
import org.hamcrest.Matchers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import reactor.core.publisher.Flux
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertTrue

// SecurityConfig/CorsProperties/GlobalExceptionHandler imported explicitly: @WebMvcTest does not
// auto-load third-party AutoConfiguration.imports entries, only beans it discovers itself.
// a short heartbeat so a quiet stream shows one without waiting 15 s
@WebMvcTest(ChatController::class, properties = ["note.sse.heartbeat-interval=20ms"])
@Import(
    SecurityConfig::class,
    CorsProperties::class,
    WebMvcPathPrefixConfig::class,
    OnboardingGuardConfig::class,
    GlobalExceptionHandler::class,
)
@ExtendWith(OutputCaptureExtension::class)
class ChatControllerTest {

    @Autowired
    lateinit var mockMvc: MockMvc

    @MockitoBean
    lateinit var chatFacade: ChatFacade

    // Required for SecurityConfig's oauth2ResourceServer{jwt{}} to build; requests authenticate via
    // the jwt() request post-processor instead, so decode() is never actually invoked.
    @MockitoBean
    lateinit var jwtDecoder: JwtDecoder

    @Test
    fun `unauthenticated request is rejected with 401`() {
        mockMvc.post("/note/chats") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"hi"}"""
        }.andExpect {
            status { isUnauthorized() }
        }
    }

    @Test
    fun `getChats returns the first page with the default size and the next cursor`() {
        val userId = UUID.randomUUID()
        val next = ListCursor(Instant.parse("2026-11-03T10:00:00Z"), UUID.randomUUID())
        Mockito.`when`(chatFacade.getChats(userId, null, 30))
            .thenReturn(KeysetPage(listOf(ChatWithNoteCount(ChatEntity(userId, "Trip planning"), 2)), next))

        mockMvc.get("/note/chats") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isOk() }
            jsonPath("$.items[0].title") { value("Trip planning") }
            jsonPath("$.items[0].noteCount") { value(2) }
            jsonPath("$.nextCursor") { value(next.encode()) }
        }
    }

    @Test
    fun `getChats passes the decoded cursor and limit, and the last page has a null cursor`() {
        val userId = UUID.randomUUID()
        val cursor = ListCursor(Instant.parse("2026-11-03T10:00:00Z"), UUID.randomUUID())
        Mockito.`when`(chatFacade.getChats(userId, cursor, 5)).thenReturn(KeysetPage(emptyList(), null))

        mockMvc.get("/note/chats?cursor=${cursor.encode()}&limit=5") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isOk() }
            jsonPath("$.items") { isEmpty() }
            jsonPath("$.nextCursor") { value(Matchers.nullValue()) }
        }
    }

    @Test
    fun `getChats rejects a broken cursor and a limit out of range`() {
        val userId = UUID.randomUUID()
        listOf("/note/chats?cursor=broken", "/note/chats?limit=0", "/note/chats?limit=101").forEach { url ->
            mockMvc.get(url) {
                with(jwt().jwt { it.claim("userId", userId.toString()) })
            }.andExpect { status { isBadRequest() } }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `getMessages uses the default page size and returns the page envelope`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val message = ChatMessageEntity(chatId, ChatMessageRole.USER, "hi", ChatMessageStatus.COMPLETE)
        val nextCursor = UUID.randomUUID()
        Mockito.`when`(chatFacade.getMessages(userId, chatId, null, 50))
            .thenReturn(ChatMessageCursorPage(listOf(message), nextCursor, true))

        mockMvc.get("/note/chats/$chatId/messages") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isOk() }
            jsonPath("$.messages[0].content") { value("hi") }
            jsonPath("$.nextCursor") { value(nextCursor.toString()) }
            jsonPath("$.hasMore") { value(true) }
            jsonPath("$.summary") { value(Matchers.nullValue()) }
        }
        Mockito.verify(chatFacade).getMessages(userId, chatId, null, 50)
    }

    @Test
    fun `getMessages propagates an explicit cursor and limit`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val before = UUID.randomUUID()
        Mockito.`when`(chatFacade.getMessages(userId, chatId, before, 25))
            .thenReturn(ChatMessageCursorPage(emptyList(), null, false))

        mockMvc.get("/note/chats/$chatId/messages") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            param("before", before.toString())
            param("limit", "25")
        }.andExpect {
            status { isOk() }
            jsonPath("$.messages") { isEmpty() }
            jsonPath("$.nextCursor") { doesNotExist() }
            jsonPath("$.hasMore") { value(false) }
        }
        Mockito.verify(chatFacade).getMessages(userId, chatId, before, 25)
    }

    @Test
    fun `getMessages rejects limits outside the allowed range`() {
        val chatId = UUID.randomUUID()

        listOf("0", "101").forEach { limit ->
            mockMvc.get("/note/chats/$chatId/messages") {
                with(jwt())
                param("limit", limit)
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("BAD_REQUEST_ERROR") }
            }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `getMessages rejects an invalid cursor`() {
        mockMvc.get("/note/chats/${UUID.randomUUID()}/messages") {
            with(jwt())
            param("before", "not-a-uuid")
        }.andExpect {
            status { isBadRequest() }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `getMessages for a chat owned by another user returns 404`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.`when`(chatFacade.getMessages(userId, chatId, null, 50))
            .thenThrow(NotFoundException("chat id=$chatId not found"))

        mockMvc.get("/note/chats/$chatId/messages") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isNotFound() }
        }
    }

    @Test
    fun `streamMessage with blank content is rejected with 400`() {
        val chatId = UUID.randomUUID()
        mockMvc.post("/note/chats/$chatId/messages") {
            with(jwt())
            header("Idempotency-Key", UUID.randomUUID())
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":""}"""
        }.andExpect {
            status { isBadRequest() }
        }
    }

    @Test
    fun `streamInitialMessage with blank content is rejected without creating a chat`() {
        mockMvc.post("/note/chats") {
            with(jwt())
            header("Idempotency-Key", UUID.randomUUID())
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"   "}"""
        }.andExpect {
            status { isBadRequest() }
            header { doesNotExist("Chat-Id") }
            header { doesNotExist("Chat-Turn-Id") }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `streamMessage returns distinct request and turn identities with append and done events`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(chatFacade.streamReply(userId, chatId, idempotencyKey, "hi", true))
            .thenReturn(
                AssistantReplyStream(
                    turnId,
                    Flux.just(
                        AssistantStreamEvent.AppendText("Hel"),
                        AssistantStreamEvent.AppendText("lo"),
                        AssistantStreamEvent.GenerationCompleted,
                    ),
                    chatId,
                )
            )

        mockMvc.post("/note/chats/$chatId/messages") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"hi","webSearchRequested":true}"""
        }.asyncDispatch().andExpect {
            status { isOk() }
            header { string("Idempotency-Key", idempotencyKey.toString()) }
            header { string("Chat-Id", chatId.toString()) }
            header { string("Chat-Turn-Id", turnId.toString()) }
            content {
                contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                string(Matchers.containsString("event:append"))
                string(Matchers.containsString("event:done"))
            }
        }
    }

    @Test
    fun `streamMessage keeps a quiet stream alive with heartbeats`() {
        // a notes search or a slow first token: nothing to send, and a proxy would cut an idle connection
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(chatFacade.streamReply(userId, chatId, idempotencyKey, "hi")).thenReturn(
            AssistantReplyStream(
                UUID.randomUUID(),
                Flux.just<AssistantStreamEvent>(AssistantStreamEvent.GenerationCompleted)
                    .delaySubscription(Duration.ofMillis(200)),
                chatId,
            )
        )

        mockMvc.post("/note/chats/$chatId/messages") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"hi"}"""
        }.asyncDispatch().andExpect {
            status { isOk() }
            content {
                string(Matchers.containsString(":keepalive"))
                string(Matchers.containsString("event:done"))
            }
        }
    }

    @Test
    fun `streamMessage sends the assistant activity as plain-text activity events`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(chatFacade.streamReply(userId, chatId, idempotencyKey, "hi"))
            .thenReturn(
                AssistantReplyStream(
                    UUID.randomUUID(),
                    Flux.just(
                        AssistantStreamEvent.Activity(AssistantActivity.SEARCHING_NOTES),
                        AssistantStreamEvent.Activity(AssistantActivity.THINKING),
                        AssistantStreamEvent.AppendText("Hi"),
                        AssistantStreamEvent.GenerationCompleted,
                    ),
                    chatId,
                )
            )

        mockMvc.post("/note/chats/$chatId/messages") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"hi"}"""
        }.asyncDispatch().andExpect {
            status { isOk() }
            content {
                string(
                    Matchers.startsWith(
                        // the opening heartbeat sends the response headers before the model's first event
                        ":keepalive\n\nevent:activity\ndata: SEARCHING_NOTES\n\nevent:activity\ndata: THINKING\n\n" +
                            "event:append\n",
                    ),
                )
            }
        }
    }

    @Test
    fun `streamMessage sends append text as JSON so leading spaces and line breaks survive SSE framing`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(chatFacade.streamReply(userId, chatId, idempotencyKey, "hi"))
            .thenReturn(
                AssistantReplyStream(
                    turnId,
                    Flux.just(
                        AssistantStreamEvent.AppendText(" world"),
                        AssistantStreamEvent.AppendText("line\n  indented"),
                        AssistantStreamEvent.GenerationCompleted,
                    ),
                    chatId,
                )
            )

        mockMvc.post("/note/chats/$chatId/messages") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"hi"}"""
        }.asyncDispatch().andExpect {
            status { isOk() }
            content {
                string(Matchers.containsString("event:append\ndata: {\"text\":\" world\"}\n\n"))
                string(Matchers.containsString("event:append\ndata: {\"text\":\"line\\n  indented\"}\n\n"))
                string(Matchers.containsString("event:done"))
            }
        }
    }

    @Test
    fun `streamInitialMessage sends the generated chat title as a JSON title event, also after done`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(chatFacade.streamReply(userId, null, idempotencyKey, "hi", true))
            .thenReturn(
                AssistantReplyStream(
                    UUID.randomUUID(),
                    Flux.just(
                        AssistantStreamEvent.AppendText("Hi"),
                        AssistantStreamEvent.GenerationCompleted,
                        AssistantStreamEvent.TitleGenerated("Say \"hi\""),
                    ),
                    chatId,
                )
            )

        mockMvc.post("/note/chats") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"hi","webSearchRequested":true}"""
        }.asyncDispatch().andExpect {
            status { isOk() }
            content {
                string(Matchers.containsString("event:done\ndata: \n\nevent:title\ndata: {\"title\":\"Say \\\"hi\\\"\"}\n\n"))
            }
        }
    }

    @Test
    fun `streamInitialMessage returns the backend-created chat and streams its first turn`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(chatFacade.streamReply(userId, null, idempotencyKey, "first question"))
            .thenReturn(
                AssistantReplyStream(
                    turnId,
                    Flux.just(AssistantStreamEvent.GenerationCompleted),
                    chatId,
                )
            )

        mockMvc.post("/note/chats") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"first question"}"""
        }.asyncDispatch().andExpect {
            status { isOk() }
            header { string("Idempotency-Key", idempotencyKey.toString()) }
            header { string("Chat-Id", chatId.toString()) }
            header { string("Chat-Turn-Id", turnId.toString()) }
            content { string(Matchers.containsString("event:done")) }
        }
    }

    @Test
    fun `streamMessage surfaces a mid-stream failure as an error SSE event, never a done event`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        Mockito.`when`(chatFacade.streamReply(userId, chatId, turnId, "hi"))
            .thenReturn(
                AssistantReplyStream(
                    turnId,
                    Flux.concat(
                        Flux.just(AssistantStreamEvent.AppendText("Hi")),
                        Flux.error(RuntimeException("boom")),
                    ),
                    chatId,
                )
            )

        mockMvc.post("/note/chats/$chatId/messages") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", turnId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"hi"}"""
        }.asyncDispatch().andExpect {
            status { isOk() }
            content {
                string(Matchers.containsString("event:append"))
                string(Matchers.containsString("event:error"))
                string(Matchers.not(Matchers.containsString("event:done")))
            }
        }
    }

    @Test
    fun `streamMessage requires a valid idempotency key`() {
        val chatId = UUID.randomUUID()
        mockMvc.post("/note/chats/$chatId/messages") {
            with(jwt())
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"hi"}"""
        }.andExpect {
            status { isBadRequest() }
        }
        mockMvc.post("/note/chats/$chatId/messages") {
            with(jwt())
            header("Idempotency-Key", "not-a-uuid")
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"hi"}"""
        }.andExpect {
            status { isBadRequest() }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `streamInitialMessage requires a valid idempotency key`() {
        listOf(null, "not-a-uuid").forEach { key ->
            mockMvc.post("/note/chats") {
                with(jwt())
                key?.let { header("Idempotency-Key", it) }
                contentType = MediaType.APPLICATION_JSON
                content = """{"content":"hi"}"""
            }.andExpect {
                status { isBadRequest() }
                header { doesNotExist("Chat-Id") }
                header { doesNotExist("Chat-Turn-Id") }
            }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `initial reservation failure exposes neither generated identity`() {
        val userId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.doThrow(IdempotencyKeyReusedException()).`when`(chatFacade)
            .streamReply(userId, null, idempotencyKey, "changed")

        mockMvc.post("/note/chats") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"content":"changed"}"""
        }.andExpect {
            status { isConflict() }
            header { doesNotExist("Chat-Id") }
            header { doesNotExist("Chat-Turn-Id") }
        }
    }

    @Test
    fun `stream reservation errors preserve HTTP status without exposing a turn header`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        listOf(
            NotFoundException("chat not found") to 404,
            IdempotencyKeyReusedException() to 409,
            ChatTurnAlreadyGeneratingException(chatId, UUID.randomUUID()) to 409,
        ).forEach { (failure, expectedStatus) ->
            Mockito.doThrow(failure).`when`(chatFacade)
                .streamReply(userId, chatId, idempotencyKey, "hi")
            mockMvc.post("/note/chats/$chatId/messages") {
                with(jwt().jwt { it.claim("userId", userId.toString()) })
                header("Idempotency-Key", idempotencyKey)
                // the browser accepts only SSE here; the JSON error must still get through
                accept = MediaType.TEXT_EVENT_STREAM
                contentType = MediaType.APPLICATION_JSON
                content = """{"content":"hi"}"""
            }.andExpect {
                status { isEqualTo(expectedStatus) }
                content { contentTypeCompatibleWith(MediaType.APPLICATION_JSON) }
                header { doesNotExist("Chat-Turn-Id") }
            }
        }
    }

    @Test
    fun `streamMessage exposes pending and terminal replay events`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        listOf(
            AssistantStreamEvent.GenerationPending(1500) to "event:pending",
            AssistantStreamEvent.GenerationCompleted to "event:done",
            AssistantStreamEvent.GenerationFailed(ChatTurnStatus.FAILED) to "event:error",
        ).forEach { (event, expectedEvent) ->
            val turnId = UUID.randomUUID()
            val idempotencyKey = UUID.randomUUID()
            Mockito.`when`(chatFacade.streamReply(userId, chatId, idempotencyKey, "hi"))
                .thenReturn(AssistantReplyStream(turnId, Flux.just(event), chatId))

            mockMvc.post("/note/chats/$chatId/messages") {
                with(jwt().jwt { it.claim("userId", userId.toString()) })
                header("Idempotency-Key", idempotencyKey)
                contentType = MediaType.APPLICATION_JSON
                content = """{"content":"hi"}"""
            }.asyncDispatch().andExpect {
                status { isOk() }
                header { string("Idempotency-Key", idempotencyKey.toString()) }
                header { string("Chat-Turn-Id", turnId.toString()) }
                content { string(Matchers.containsString(expectedEvent)) }
            }
        }
    }

    @Test
    fun `cancelTurn returns no content`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()

        mockMvc.post("/note/chats/$chatId/turns/$turnId/cancel") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isNoContent() }
        }
        Mockito.verify(chatFacade).cancelTurn(userId, chatId, turnId)
    }

    @Test
    fun `summarizeChat accepts generation and returns the placeholder`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val createdAt = Instant.parse("2026-09-09T10:15:30Z")
        val note = NoteEntity(userId, null, NoteSource.CHAT_SUMMARY, NoteStatus.GENERATING).apply {
            this.createdAt = createdAt
        }
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(chatFacade.requestSummary(userId, chatId, idempotencyKey, SummaryMode.CREATE, null)).thenReturn(note)

        mockMvc.post("/note/chats/$chatId/summarize") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
        }.andExpect {
            status { isAccepted() }
            header { doesNotExist("Location") }
            header { string("Idempotency-Key", idempotencyKey.toString()) }
            jsonPath("$.noteId") { value(note.id.toString()) }
            jsonPath("$.chatId") { value(chatId.toString()) }
            jsonPath("$.status") { value("GENERATING") }
            jsonPath("$.createdAt") { value("2026-09-09T10:15:30Z") }
            jsonPath("$.content") { doesNotExist() }
        }
    }

    @Test
    fun `summarizeChat passes the chosen constellation of a new note`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val constellationId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val note = NoteEntity(userId, null, NoteSource.CHAT_SUMMARY, NoteStatus.GENERATING)
        Mockito.`when`(
            chatFacade.requestSummary(userId, chatId, idempotencyKey, SummaryMode.CREATE, null, constellationId),
        ).thenReturn(note)

        mockMvc.post("/note/chats/$chatId/summarize") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"mode":"CREATE","constellationId":"$constellationId"}"""
        }.andExpect {
            status { isAccepted() }
            jsonPath("$.noteId") { value(note.id.toString()) }
        }
    }

    @Test
    fun `summarizeChat passes the chosen parent note of a new note`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val parentNoteId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val note = NoteEntity(userId, null, NoteSource.CHAT_SUMMARY, NoteStatus.GENERATING)
        Mockito.`when`(
            chatFacade.requestSummary(userId, chatId, idempotencyKey, SummaryMode.CREATE, null, null, parentNoteId),
        ).thenReturn(note)

        mockMvc.post("/note/chats/$chatId/summarize") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"mode":"CREATE","parentNoteId":"$parentNoteId"}"""
        }.andExpect {
            status { isAccepted() }
            jsonPath("$.noteId") { value(note.id.toString()) }
        }
    }

    @Test
    fun `summarizeChat passes the user's title of a new note`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val note = NoteEntity(userId, null, NoteSource.CHAT_SUMMARY, NoteStatus.GENERATING, "Giant Steps")
        Mockito.`when`(
            chatFacade.requestSummary(
                userId, chatId, idempotencyKey, SummaryMode.CREATE, null, null, null, " Giant Steps ",
            ),
        ).thenReturn(note)

        mockMvc.post("/note/chats/$chatId/summarize") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"mode":"CREATE","title":" Giant Steps "}"""
        }.andExpect {
            status { isAccepted() }
            jsonPath("$.noteId") { value(note.id.toString()) }
        }
    }

    @Test
    fun `summarizeChat requires an idempotency key`() {
        mockMvc.post("/note/chats/${UUID.randomUUID()}/summarize") {
            with(jwt())
        }.andExpect {
            status { isBadRequest() }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `summarizeChat rejects an invalid idempotency key`() {
        mockMvc.post("/note/chats/${UUID.randomUUID()}/summarize") {
            with(jwt())
            header("Idempotency-Key", "not-a-uuid")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("BAD_REQUEST_ERROR") }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `summarizeChat rejects an empty idempotency key`() {
        mockMvc.post("/note/chats/${UUID.randomUUID()}/summarize") {
            with(jwt())
            header("Idempotency-Key", "")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("BAD_REQUEST_ERROR") }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `summarizeChat replay preserves the accepted representation for every current note status`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()

        listOf(NoteStatus.GENERATING, NoteStatus.READY, NoteStatus.FAILED).forEach { currentStatus ->
            val idempotencyKey = UUID.randomUUID()
            val note = NoteEntity(userId, "current content", NoteSource.CHAT_SUMMARY, currentStatus)
            Mockito.`when`(chatFacade.requestSummary(userId, chatId, idempotencyKey, SummaryMode.CREATE, null)).thenReturn(note)

            mockMvc.post("/note/chats/$chatId/summarize") {
                with(jwt().jwt { it.claim("userId", userId.toString()) })
                header("Idempotency-Key", idempotencyKey)
            }.andExpect {
                status { isAccepted() }
                header { string("Idempotency-Key", idempotencyKey.toString()) }
                jsonPath("$.noteId") { value(note.id.toString()) }
                jsonPath("$.status") { value("GENERATING") }
            }
        }
    }

    @Test
    fun `summarizeChat rejects reuse of a key for another chat`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(chatFacade.requestSummary(userId, chatId, idempotencyKey, SummaryMode.CREATE, null))
            .thenThrow(IdempotencyKeyReusedException())

        mockMvc.post("/note/chats/$chatId/summarize") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", idempotencyKey)
        }.andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("IDEMPOTENCY_KEY_REUSED") }
        }
    }

    @Test
    fun `summarizeChat logs an internal idempotency invariant failure`(output: CapturedOutput) {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val messages = listOf(
            "summary request reservation detected an idempotency conflict, " +
                    "but the request created by the winning transaction could not be loaded",
            "summary request was loaded after an idempotent retry, " +
                    "but its referenced note could not be found",
        )

        messages.forEach { message ->
            val idempotencyKey = UUID.randomUUID()
            Mockito.`when`(chatFacade.requestSummary(userId, chatId, idempotencyKey, SummaryMode.CREATE, null))
                .thenThrow(InternalException(message))

            mockMvc.post("/note/chats/$chatId/summarize") {
                with(jwt().jwt { it.claim("userId", userId.toString()) })
                header("Idempotency-Key", idempotencyKey)
            }.andExpect {
                status { isInternalServerError() }
                jsonPath("$.code") { value("INTERNAL_ERROR") }
            }
            assertTrue(output.out.contains(message))
        }
    }

    @Test
    fun `summarizeChat for a chat owned by another user returns 404`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.`when`(chatFacade.requestSummary(
            anyValue(), anyValue(), anyValue(), anyValue(), Mockito.isNull(), Mockito.isNull(), Mockito.isNull(),
            Mockito.isNull(), Mockito.isNull(),
        ))
            .thenThrow(NotFoundException("chat id=$chatId not found"))

        mockMvc.post("/note/chats/$chatId/summarize") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", UUID.randomUUID())
        }.andExpect {
            status { isNotFound() }
        }
    }

    @Test
    fun `summarizeChat for a chat with no messages returns 400`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.`when`(chatFacade.requestSummary(
            anyValue(), anyValue(), anyValue(), anyValue(), Mockito.isNull(), Mockito.isNull(), Mockito.isNull(),
            Mockito.isNull(), Mockito.isNull(),
        ))
            .thenThrow(BadRequestException("chat id=$chatId has no messages to summarize"))

        mockMvc.post("/note/chats/$chatId/summarize") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", UUID.randomUUID())
        }.andExpect {
            status { isBadRequest() }
        }
    }

    @Test
    fun `getChat returns one owned chat with its note count`() {
        val userId = UUID.randomUUID()
        val chat = ChatEntity(userId, "Trip planning")
        Mockito.`when`(chatFacade.getChat(userId, chat.id)).thenReturn(ChatWithNoteCount(chat, 1))

        mockMvc.get("/note/chats/${chat.id}") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isOk() }
            jsonPath("$.id") { value(chat.id.toString()) }
            jsonPath("$.noteCount") { value(1) }
        }
    }

    @Test
    fun `getChat maps a missing chat to 404`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.`when`(chatFacade.getChat(userId, chatId)).thenThrow(NotFoundException("chat id=$chatId not found"))

        mockMvc.get("/note/chats/$chatId") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isNotFound() }
        }
    }

    @Test
    fun `renameChat passes the raw title to the facade and returns the renamed chat`() {
        val userId = UUID.randomUUID()
        val chat = ChatEntity(userId, "Renamed")
        Mockito.`when`(chatFacade.renameChat(userId, chat.id, " Renamed ")).thenReturn(ChatWithNoteCount(chat, 0))

        mockMvc.patch("/note/chats/${chat.id}") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":" Renamed "}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.title") { value("Renamed") }
            jsonPath("$.noteCount") { value(0) }
        }
    }

    @Test
    fun `renameChat rejects a blank body title with 400`() {
        mockMvc.patch("/note/chats/${UUID.randomUUID()}") {
            with(jwt().jwt { it.claim("userId", UUID.randomUUID().toString()) })
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":""}"""
        }.andExpect {
            status { isBadRequest() }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `renameChat accepts a title of 50 emoji at the 100 UTF-16 char transport bound`() {
        val userId = UUID.randomUUID()
        val chat = ChatEntity(userId, "😀".repeat(50))
        Mockito.`when`(chatFacade.renameChat(userId, chat.id, chat.title)).thenReturn(ChatWithNoteCount(chat, 0))

        mockMvc.patch("/note/chats/${chat.id}") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":"${chat.title}"}"""
        }.andExpect {
            status { isOk() }
        }
    }

    @Test
    fun `renameChat rejects a body title over 100 UTF-16 chars before the facade`() {
        mockMvc.patch("/note/chats/${UUID.randomUUID()}") {
            with(jwt().jwt { it.claim("userId", UUID.randomUUID().toString()) })
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":"${"a".repeat(101)}"}"""
        }.andExpect {
            status { isBadRequest() }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `renameChat maps a service title rule violation to 400`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val title = "a".repeat(51)
        Mockito.`when`(chatFacade.renameChat(userId, chatId, title))
            .thenThrow(BadRequestException("title must be 1 to 50 characters"))

        mockMvc.patch("/note/chats/$chatId") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":"$title"}"""
        }.andExpect {
            status { isBadRequest() }
        }
    }

    @Test
    fun `deleteChat returns 204`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()

        mockMvc.delete("/note/chats/$chatId") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isNoContent() }
        }
        Mockito.verify(chatFacade).deleteChat(userId, chatId)
    }

    @Test
    fun `deleteChat maps an active turn to 409`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.doThrow(ChatTurnAlreadyGeneratingException(chatId, UUID.randomUUID()))
            .`when`(chatFacade).deleteChat(userId, chatId)

        mockMvc.delete("/note/chats/$chatId") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isConflict() }
        }
    }

    @Test
    fun `deleteChat maps a missing chat to 404`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.doThrow(NotFoundException("chat id=$chatId not found")).`when`(chatFacade).deleteChat(userId, chatId)

        mockMvc.delete("/note/chats/$chatId") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isNotFound() }
        }
    }

    @Test
    fun `summarizeChat without a body creates and reports GENERATING`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val key = UUID.randomUUID()
        val note = NoteEntity(userId, null, NoteSource.CHAT_SUMMARY, NoteStatus.GENERATING)
        Mockito.`when`(chatFacade.requestSummary(userId, chatId, key, SummaryMode.CREATE, null)).thenReturn(note)

        mockMvc.post("/note/chats/$chatId/summarize") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", key)
        }.andExpect {
            status { isAccepted() }
            jsonPath("$.status") { value("GENERATING") }
        }
    }

    @Test
    fun `summarizeChat passes an update request and reports the note status`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val key = UUID.randomUUID()
        val note = NoteEntity(userId, "body", NoteSource.CHAT_SUMMARY, NoteStatus.READY)
        Mockito.`when`(chatFacade.requestSummary(userId, chatId, key, SummaryMode.UPDATE, note.id)).thenReturn(note)

        mockMvc.post("/note/chats/$chatId/summarize") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
            header("Idempotency-Key", key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"mode":"UPDATE","targetNoteId":"${note.id}"}"""
        }.andExpect {
            status { isAccepted() }
            jsonPath("$.noteId") { value(note.id.toString()) }
            jsonPath("$.status") { value("READY") }
        }
    }

    @Test
    fun `summarizeChat rejects an unknown mode`() {
        mockMvc.post("/note/chats/${UUID.randomUUID()}/summarize") {
            with(jwt())
            header("Idempotency-Key", UUID.randomUUID())
            contentType = MediaType.APPLICATION_JSON
            content = """{"mode":"REWRITE"}"""
        }.andExpect {
            status { isBadRequest() }
        }
        Mockito.verifyNoInteractions(chatFacade)
    }

    @Test
    fun `getMessages exposes the summary state of the latest page`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val summary = CurrentChatSummary(UUID.randomUUID(), "Ownership", UUID.randomUUID())
        Mockito.`when`(chatFacade.getMessages(userId, chatId, null, 50))
            .thenReturn(ChatMessageCursorPage(emptyList(), null, false, summary))

        mockMvc.get("/note/chats/$chatId/messages") {
            with(jwt().jwt { it.claim("userId", userId.toString()) })
        }.andExpect {
            status { isOk() }
            jsonPath("$.summary.noteId") { value(summary.noteId.toString()) }
            jsonPath("$.summary.noteTitle") { value("Ownership") }
            jsonPath("$.summary.throughMessageId") { value(summary.throughMessageId.toString()) }
        }
    }
}
