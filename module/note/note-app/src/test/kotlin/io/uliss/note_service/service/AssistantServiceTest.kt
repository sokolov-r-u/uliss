package io.uliss.note_service.service

import org.slf4j.LoggerFactory
import org.springframework.ai.chat.messages.AbstractMessage
import io.uliss.note_service.dto.internal.ChatHistoryCut
import io.uliss.note_service.dto.internal.ChatContext
import io.uliss.note_service.dto.internal.ChatContextNote
import ch.qos.logback.core.read.ListAppender
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import io.uliss.exception.common.InternalException
import io.uliss.exception.common.NotFoundException
import io.uliss.note_service.anyValue
import io.uliss.note_service.eqValue
import io.uliss.note_service.captorFor
import io.uliss.note_service.captureValue
import io.uliss.note_service.dto.internal.AssistantActivity
import io.uliss.note_service.dto.internal.AssistantStreamEvent
import io.uliss.note_service.dto.internal.ChatTurnRequestResolution
import io.uliss.note_service.dto.internal.UserBackground
import io.uliss.note_service.exception.ChatReplyNotRetryableException
import io.uliss.note_service.exception.ChatTurnAlreadyGeneratingException
import io.uliss.note_service.exception.IdempotencyKeyReusedException
import io.uliss.note_service.model.ChatMessageEntity
import io.uliss.note_service.model.ChatMessageRole
import io.uliss.note_service.model.ChatMessageStatus
import io.uliss.note_service.model.projection.ChatTurn
import io.uliss.note_service.model.projection.ChatTurnStatus
import io.uliss.note_service.model.projection.RequestFingerprint
import io.uliss.note_service.policy.ChatTurnExecutionPolicy
import io.uliss.note_service.repository.ChatMessageRepository
import io.uliss.note_service.repository.ChatRepository
import io.uliss.note_service.repository.ChatTurnStore
import io.uliss.note_service.service.tool.NoteSearch
import io.uliss.note_service.service.tool.NotesSearchProperties
import io.uliss.note_service.service.tool.NotesSearchTool
import io.uliss.note_service.util.ChatPrompts
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.metadata.ChatResponseMetadata
import org.springframework.ai.chat.metadata.ChatGenerationMetadata
import org.springframework.ai.chat.metadata.DefaultUsage
import org.springframework.ai.chat.metadata.FinishReasonCategory
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import org.springframework.ai.openai.responses.OpenAiResponsesMetadata
import reactor.core.publisher.Flux
import reactor.core.publisher.Sinks
import reactor.test.StepVerifier
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AssistantServiceTest {

    private val chatClient = Mockito.mock(ChatClient::class.java)
    private val chatTurnService = Mockito.mock(ChatTurnService::class.java)
    private val assistantService = AssistantService(
        chatClient,
        chatTurnService,
        AssistantProperties(temperature = 0.7),
        NotesSearchProperties(),
        Mockito.mock(OpenAiWebSearch::class.java),
        Mockito.mock(dev.openfeature.sdk.Client::class.java),
    )
    private val noSearch = NoteSearch { _, _, _ -> emptyList() }
    private val requestSpec = Mockito.mock(ChatClient.ChatClientRequestSpec::class.java)

    private fun history(chatId: UUID, turnId: UUID) = listOf(
        ChatMessageEntity(chatId, ChatMessageRole.USER, "hi", ChatMessageStatus.COMPLETE, turnId),
        ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "hello", ChatMessageStatus.COMPLETE),
    )

    private fun turn(userId: UUID, chatId: UUID, turnId: UUID, status: ChatTurnStatus, attempt: Int = 1) = ChatTurn(
        id = turnId,
        userId = userId,
        chatId = chatId,
        idempotencyKey = turnId,
        requestFingerprint = RequestFingerprint.from(ByteArray(32) { 1 }),
        status = status,
        attempt = attempt,
        leaseUntil = if (status == ChatTurnStatus.GENERATING) Instant.now().plusSeconds(60) else null,
        retryAfterMs = if (status == ChatTurnStatus.GENERATING) 60_000 else 0,
    )

    private fun replies(vararg texts: String): Flux<ChatResponse> =
        Flux.fromArray(texts).map { ChatResponse(listOf(Generation(AssistantMessage(it)))) }

    /** The final stream chunk carries only usage, without generated text. */
    private fun usageChunk(promptTokens: Int, cachedTokens: Long) = ChatResponse(
        emptyList(),
        ChatResponseMetadata.builder()
            .usage(DefaultUsage(promptTokens, 10, promptTokens + 10, null, cachedTokens, null))
            .build(),
    )

    private fun mockRequestChain() {
        Mockito.`when`(chatClient.prompt()).thenReturn(requestSpec)
        Mockito.`when`(requestSpec.system(ChatPrompts.CHAT_SYSTEM_PROMPT)).thenReturn(requestSpec)
        Mockito.`when`(requestSpec.messages(anyValue<List<Message>>())).thenReturn(requestSpec)
        Mockito.`when`(requestSpec.options(anyValue<OpenAiResponsesChatOptions.Builder>())).thenReturn(requestSpec)
        Mockito.`when`(requestSpec.tools(anyValue<Any>())).thenReturn(requestSpec)
    }

    /** The notes search tool registered on the provider request. */
    private fun registeredTool(): NotesSearchTool = Mockito.mockingDetails(requestSpec).invocations
        .single { it.method.name == "tools" }
        .rawArguments.flatMap { (it as? Array<*>)?.toList() ?: listOf(it) }
        .filterIsInstance<NotesSearchTool>()
        .single()

    @Test
    fun `a notes search reports its activity and keeps it out of the saved reply`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val turn = turn(userId, chatId, turnId, ChatTurnStatus.GENERATING)
        val streamResponseSpec = Mockito.mock(ChatClient.StreamResponseSpec::class.java)
        val queries = mutableListOf<String>()
        mockRequestChain()
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue("my taste?"), anyValue(), anyValue(), eqValue(false)))
            .thenReturn(ChatTurnRequestResolution.StartGeneration(turn, history(chatId, turnId)))
        Mockito.`when`(chatTurnService.extendLease(turn)).thenReturn(true)
        Mockito.`when`(requestSpec.stream()).thenReturn(streamResponseSpec)
        Mockito.`when`(streamResponseSpec.chatResponse()).thenReturn(Flux.defer {
            registeredTool().searchNotes("music")
            replies("Psych", " rock")
        })
        Mockito.`when`(
            chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "Psych rock", ChatTurnStatus.COMPLETE)
        ).thenReturn(true)

        val search = NoteSearch { query, _, _ -> queries += query; emptyList() }
        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "my taste?", search).events)
            .expectNext(
                AssistantStreamEvent.Activity(AssistantActivity.SEARCHING_NOTES),
                AssistantStreamEvent.Activity(AssistantActivity.THINKING),
                AssistantStreamEvent.AppendText("Psych"),
                AssistantStreamEvent.AppendText(" rock"),
                AssistantStreamEvent.GenerationCompleted,
            )
            .verifyComplete()

        assertEquals(listOf("music"), queries)
        Mockito.verify(chatTurnService).extendLease(turn)
        Mockito.verify(chatTurnService)
            .finishGenerationAttempt(userId, chatId, turnId, 1, "Psych rock", ChatTurnStatus.COMPLETE)
    }

    @Test
    fun `new turn emits tokens and waits for durable COMPLETE finalization before done`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val turn = turn(userId, chatId, turnId, ChatTurnStatus.GENERATING).copy(idempotencyKey = idempotencyKey)
        val streamResponseSpec = Mockito.mock(ChatClient.StreamResponseSpec::class.java)
        val persistenceStarted = CountDownLatch(1)
        val releasePersistence = CountDownLatch(1)
        mockRequestChain()
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(idempotencyKey), eqValue("hi"), anyValue(), anyValue(), eqValue(false)))
            .thenReturn(ChatTurnRequestResolution.StartGeneration(turn, history(chatId, turnId)))
        Mockito.`when`(requestSpec.stream()).thenReturn(streamResponseSpec)
        Mockito.`when`(streamResponseSpec.chatResponse())
            .thenReturn(
                Flux.concat(
                    replies("Hel", "lo"),
                    Flux.just(usageChunk(promptTokens = 2_000, cachedTokens = 1_536))
                )
            )
        Mockito.`when`(
            chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "Hello", ChatTurnStatus.COMPLETE)
        ).thenAnswer {
            persistenceStarted.countDown()
            assertTrue(releasePersistence.await(1, TimeUnit.SECONDS))
            true
        }

        val reply = assistantService.streamReply(userId, chatId, idempotencyKey, "hi", noSearch)
        assertEquals(turnId, reply.turnId)
        StepVerifier.create(reply.events)
            .expectNext(AssistantStreamEvent.AppendText("Hel"), AssistantStreamEvent.AppendText("lo"))
            .then { assertTrue(persistenceStarted.await(1, TimeUnit.SECONDS)) }
            .expectNoEvent(Duration.ofMillis(100))
            .then(releasePersistence::countDown)
            .expectNext(AssistantStreamEvent.GenerationCompleted)
            .verifyComplete()

        val captor = captorFor<List<Message>>(List::class.java)
        Mockito.verify(requestSpec).messages(captor.captureValue())
        assertEquals("hi", (captor.value[0] as UserMessage).text)
        assertEquals("hello", (captor.value[1] as AssistantMessage).text)
        val options = (Mockito.mockingDetails(requestSpec).invocations
            .single { it.method.name == "options" }
            .arguments[0] as OpenAiResponsesChatOptions.Builder).build()
        assertEquals("none", options.reasoningEffort)
        assertEquals("low", options.verbosity)
        assertEquals(0.7, options.temperature)
        assertEquals(chatId.toString(), options.promptCacheKey)
    }

    @Test
    fun `failed stream finalizes PARTIAL after content and propagates the provider error`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val start = ChatTurnRequestResolution.StartGeneration(
            turn(userId, chatId, turnId, ChatTurnStatus.GENERATING),
            history(chatId, turnId),
        )
        val streamResponseSpec = Mockito.mock(ChatClient.StreamResponseSpec::class.java)
        mockRequestChain()
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue("hi"), anyValue(), anyValue(), eqValue(false))).thenReturn(start)
        Mockito.`when`(requestSpec.stream()).thenReturn(streamResponseSpec)
        Mockito.`when`(streamResponseSpec.chatResponse())
            .thenReturn(Flux.concat(replies("Hi"), Flux.error(RuntimeException("boom"))))
        Mockito.`when`(
            chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "Hi", ChatTurnStatus.PARTIAL)
        ).thenReturn(true)

        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
            .expectNext(AssistantStreamEvent.AppendText("Hi"))
            .expectError(RuntimeException::class.java)
            .verify(Duration.ofSeconds(1))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "The album"])
    fun `a truncated completion saves the interrupted result before publishing its status`(content: String) {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val terminalChunk = ChatResponse(listOf(Generation(
            AssistantMessage(""),
            ChatGenerationMetadata.builder().finishReasonCategory(FinishReasonCategory.TRUNCATED).build(),
        )))
        val textChunks = if (content.isEmpty()) Flux.empty() else replies(content)
        startGeneration(userId, chatId, turnId, textChunks.concatWithValues(terminalChunk, usageChunk(100, 0)))
        val status = if (content.isEmpty()) ChatTurnStatus.FAILED else ChatTurnStatus.PARTIAL
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, content, status)).thenReturn(true)
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, content, ChatTurnStatus.COMPLETE))
            .thenReturn(true)
        val expected = buildList {
            if (content.isNotEmpty()) add(AssistantStreamEvent.AppendText(content))
            add(AssistantStreamEvent.GenerationFailed(status))
        }

        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
            .expectNextSequence(expected)
            .verifyComplete()

        Mockito.verify(chatTurnService).finishGenerationAttempt(userId, chatId, turnId, 1, content, status)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a completed refusal is shown and persisted exactly once`(alreadyStreamed: Boolean) {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val refusal = "I can’t help with that request."
        val terminalChunk = ChatResponse(listOf(Generation(
            AssistantMessage(""),
            ChatGenerationMetadata.builder().finishReasonCategory(FinishReasonCategory.FILTERED)
                .metadata(OpenAiResponsesMetadata.STATUS, "completed")
                .metadata(OpenAiResponsesMetadata.REFUSAL, refusal)
                .build(),
        )))
        val textChunks = if (alreadyStreamed) replies(refusal) else Flux.empty()
        startGeneration(userId, chatId, turnId, textChunks.concatWithValues(terminalChunk))
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, refusal, ChatTurnStatus.COMPLETE))
            .thenReturn(true)
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "", ChatTurnStatus.COMPLETE))
            .thenReturn(true)

        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
            .expectNext(AssistantStreamEvent.AppendText(refusal), AssistantStreamEvent.GenerationCompleted)
            .verifyComplete()

        Mockito.verify(chatTurnService).finishGenerationAttempt(userId, chatId, turnId, 1, refusal, ChatTurnStatus.COMPLETE)
    }

    @ParameterizedTest
    @CsvSource(
        "FILTERED, incomplete, FAILED, ''",
        "FILTERED, incomplete, PARTIAL, Draft",
        "TOOL_CALL, completed, FAILED, ''",
        "OTHER, incomplete, PARTIAL, Draft",
        "OTHER, completed, COMPLETE, Answer",
        "COMPLETED, completed, COMPLETE, Answer",
    )
    fun `the terminal provider reason controls the saved outcome`(
        category: FinishReasonCategory,
        providerStatus: String,
        turnStatus: ChatTurnStatus,
        content: String,
    ) {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val terminalChunk = ChatResponse(listOf(Generation(
            AssistantMessage(""),
            ChatGenerationMetadata.builder().finishReasonCategory(category)
                .metadata(OpenAiResponsesMetadata.STATUS, providerStatus)
                .build(),
        )))
        val textChunks = if (content.isEmpty()) Flux.empty() else replies(content)
        startGeneration(userId, chatId, turnId, textChunks.concatWithValues(terminalChunk))
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, content, ChatTurnStatus.COMPLETE))
            .thenReturn(true)
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, content, turnStatus))
            .thenReturn(true)
        val expected = buildList {
            if (content.isNotEmpty()) add(AssistantStreamEvent.AppendText(content))
            add(if (turnStatus == ChatTurnStatus.COMPLETE) {
                AssistantStreamEvent.GenerationCompleted
            } else {
                AssistantStreamEvent.GenerationFailed(turnStatus)
            })
        }
        val logger = LoggerFactory.getLogger(AssistantService::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
                .expectNextSequence(expected)
                .verifyComplete()
        } finally {
            logger.detachAppender(appender)
        }

        Mockito.verify(chatTurnService).finishGenerationAttempt(userId, chatId, turnId, 1, content, turnStatus)
        if (category == FinishReasonCategory.OTHER) {
            val warning = appender.list.single { it.level == Level.WARN }.formattedMessage
            assertTrue(warning.contains("chat=$chatId turn=$turnId"))
            assertTrue(warning.contains(providerStatus))
            assertFalse(warning.contains(content))
        }
    }

    @Test
    fun `failed stream finalizes FAILED when no content arrived`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val start = ChatTurnRequestResolution.StartGeneration(
            turn(userId, chatId, turnId, ChatTurnStatus.GENERATING),
            history(chatId, turnId),
        )
        val streamResponseSpec = Mockito.mock(ChatClient.StreamResponseSpec::class.java)
        mockRequestChain()
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue("hi"), anyValue(), anyValue(), eqValue(false))).thenReturn(start)
        Mockito.`when`(requestSpec.stream()).thenReturn(streamResponseSpec)
        Mockito.`when`(streamResponseSpec.chatResponse()).thenReturn(Flux.error(RuntimeException("boom")))
        Mockito.`when`(
            chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "", ChatTurnStatus.FAILED)
        ).thenReturn(true)

        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
            .expectError(RuntimeException::class.java)
            .verify(Duration.ofSeconds(1))
    }

    @Test
    fun `provider setup starts on subscription and a synchronous failure finalizes FAILED`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val start = ChatTurnRequestResolution.StartGeneration(
            turn(userId, chatId, turnId, ChatTurnStatus.GENERATING).copy(idempotencyKey = idempotencyKey),
            history(chatId, turnId),
        )
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(idempotencyKey), eqValue("hi"), anyValue(), anyValue(), eqValue(false)))
            .thenReturn(start)
        Mockito.doThrow(RuntimeException("provider setup failed")).`when`(chatClient).prompt()
        Mockito.`when`(
            chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "", ChatTurnStatus.FAILED)
        ).thenReturn(true)

        val reply = assistantService.streamReply(userId, chatId, idempotencyKey, "hi", noSearch)
        Mockito.verify(chatClient, Mockito.never()).prompt()

        StepVerifier.create(reply.events)
            .expectErrorMatches { it.message == "provider setup failed" }
            .verify(Duration.ofSeconds(1))
        Mockito.verify(chatTurnService)
            .finishGenerationAttempt(userId, chatId, turnId, 1, "", ChatTurnStatus.FAILED)
    }

    @Test
    fun `terminal and pending replays do not call the provider`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val complete = turn(userId, chatId, turnId, ChatTurnStatus.COMPLETE).copy(idempotencyKey = idempotencyKey)
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(idempotencyKey), eqValue("hi"), anyValue(), anyValue(), eqValue(false)))
            .thenReturn(ChatTurnRequestResolution.AlreadyFinished(complete))

        val replay = assistantService.streamReply(userId, chatId, idempotencyKey, "hi", noSearch)
        assertEquals(turnId, replay.turnId)
        StepVerifier.create(replay.events)
            .expectNext(AssistantStreamEvent.GenerationCompleted)
            .verifyComplete()

        val pendingTurnId = UUID.randomUUID()
        val pending = turn(userId, chatId, pendingTurnId, ChatTurnStatus.GENERATING)
            .copy(idempotencyKey = idempotencyKey)
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(idempotencyKey), eqValue("next"), anyValue(), anyValue(), eqValue(false)))
            .thenReturn(ChatTurnRequestResolution.AlreadyGenerating(pending))
        val pendingReply = assistantService.streamReply(userId, chatId, idempotencyKey, "next", noSearch)
        assertEquals(pendingTurnId, pendingReply.turnId)
        StepVerifier.create(pendingReply.events)
            .expectNext(AssistantStreamEvent.GenerationPending(60_000))
            .verifyComplete()

        Mockito.verifyNoInteractions(chatClient)
    }

    @Test
    fun `empty or blank assistant replies of any status are not sent to the provider`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val history = listOf(
            ChatMessageEntity(chatId, ChatMessageRole.USER, "first", ChatMessageStatus.COMPLETE),
            ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "", ChatMessageStatus.FAILED),
            ChatMessageEntity(chatId, ChatMessageRole.USER, "second", ChatMessageStatus.COMPLETE),
            ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "", ChatMessageStatus.CANCELED),
            ChatMessageEntity(chatId, ChatMessageRole.USER, "third", ChatMessageStatus.COMPLETE),
            // whitespace carries nothing either, whatever the status
            ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, " \n", ChatMessageStatus.COMPLETE),
            ChatMessageEntity(chatId, ChatMessageRole.USER, "fourth", ChatMessageStatus.COMPLETE),
            ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "half", ChatMessageStatus.PARTIAL),
            ChatMessageEntity(chatId, ChatMessageRole.USER, "hi", ChatMessageStatus.COMPLETE, turnId),
        )
        val streamResponseSpec = Mockito.mock(ChatClient.StreamResponseSpec::class.java)
        mockRequestChain()
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue("hi"), anyValue(), anyValue(), eqValue(false))).thenReturn(
            ChatTurnRequestResolution.StartGeneration(turn(userId, chatId, turnId, ChatTurnStatus.GENERATING), history)
        )
        Mockito.`when`(requestSpec.stream()).thenReturn(streamResponseSpec)
        Mockito.`when`(streamResponseSpec.chatResponse()).thenReturn(replies("ok"))
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "ok", ChatTurnStatus.COMPLETE))
            .thenReturn(true)

        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
            .expectNext(AssistantStreamEvent.AppendText("ok"), AssistantStreamEvent.GenerationCompleted)
            .verifyComplete()

        val captor = captorFor<List<Message>>(List::class.java)
        Mockito.verify(requestSpec).messages(captor.captureValue())
        assertEquals(listOf("first", "second", "third", "fourth", "half", "hi"), captor.value.map { it.text })
    }

    private fun staleFinalization(userId: UUID, chatId: UUID, turnId: UUID) {
        val start = ChatTurnRequestResolution.StartGeneration(
            turn(userId, chatId, turnId, ChatTurnStatus.GENERATING),
            history(chatId, turnId),
        )
        val streamResponseSpec = Mockito.mock(ChatClient.StreamResponseSpec::class.java)
        mockRequestChain()
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue("hi"), anyValue(), anyValue(), eqValue(false))).thenReturn(start)
        Mockito.`when`(requestSpec.stream()).thenReturn(streamResponseSpec)
        Mockito.`when`(streamResponseSpec.chatResponse()).thenReturn(replies("obsolete"))
        Mockito.`when`(
            chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "obsolete", ChatTurnStatus.COMPLETE)
        ).thenReturn(false)
    }

    @Test
    fun `attempt canceled during generation ends with its canceled outcome, not done or an error`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        staleFinalization(userId, chatId, turnId)
        Mockito.`when`(chatTurnService.getTurn(userId, turnId))
            .thenReturn(turn(userId, chatId, turnId, ChatTurnStatus.CANCELED))

        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
            .expectNext(AssistantStreamEvent.AppendText("obsolete"))
            .expectNext(AssistantStreamEvent.GenerationFailed(ChatTurnStatus.CANCELED))
            .verifyComplete()
    }

    @Test
    fun `attempt reclaimed by a newer one ends as pending`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        staleFinalization(userId, chatId, turnId)
        Mockito.`when`(chatTurnService.getTurn(userId, turnId))
            .thenReturn(turn(userId, chatId, turnId, ChatTurnStatus.GENERATING, attempt = 2))

        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
            .expectNext(AssistantStreamEvent.AppendText("obsolete"))
            .expectNext(AssistantStreamEvent.GenerationPending(60_000))
            .verifyComplete()
    }

    @Test
    fun `the user profile and description go to the model as data in a system message ahead of the history`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        startGeneration(userId, chatId, turnId, replies("ok"))
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "ok", ChatTurnStatus.COMPLETE))
            .thenReturn(true)

        val background = UserBackground("Loves jazz.", "Designer in Lisbon.")
        val reply = assistantService.streamReply(userId, chatId, turnId, "hi", noSearch, userBackground = background)
        StepVerifier.create(reply.events).expectNextCount(2).verifyComplete()

        val captor = captorFor<List<Message>>(List::class.java)
        Mockito.verify(requestSpec).messages(captor.captureValue())
        val profile = captor.value[0] as SystemMessage
        assertEquals(ChatPrompts.userBackgroundMessage(background), profile.text)
        assertTrue(profile.text.orEmpty().contains("Loves jazz."), "the profile itself reaches the model")
        assertTrue(profile.text.orEmpty().contains("Designer in Lisbon."), "the user's own description reaches it too")
        assertEquals("hi", (captor.value[1] as UserMessage).text)
    }

    @Test
    fun `a summarized chat's notes follow the background, and the turn logs its counts without any text`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val notes = listOf(
            ChatContextNote(UUID.randomUUID(), "Bowie", "Loves Low.", true),
            ChatContextNote(UUID.randomUUID(), null, "Blackstar.", false),
        )
        val overlap = ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "Try Heroes.", ChatMessageStatus.COMPLETE)
        val question = ChatMessageEntity(chatId, ChatMessageRole.USER, "secret question", ChatMessageStatus.COMPLETE, turnId)
        startGeneration(userId, chatId, turnId, replies("ok"))
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue("hi"), anyValue(), anyValue(), eqValue(false))).thenReturn(
            ChatTurnRequestResolution.StartGeneration(
                turn(userId, chatId, turnId, ChatTurnStatus.GENERATING),
                listOf(overlap, question),
                ChatHistoryCut(notes, overlap = 1, skipped = 7),
            )
        )
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "ok", ChatTurnStatus.COMPLETE))
            .thenReturn(true)
        val logger = LoggerFactory.getLogger(AssistantService::class.java) as Logger
        val logEvents = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(logEvents)

        val background = UserBackground("Loves jazz.", null)
        try {
            val reply = assistantService.streamReply(userId, chatId, turnId, "hi", noSearch, userBackground = background)
            StepVerifier.create(reply.events).expectNextCount(2).verifyComplete()
        } finally {
            logger.detachAppender(logEvents)
        }

        val captor = captorFor<List<Message>>(List::class.java)
        Mockito.verify(requestSpec).messages(captor.captureValue())
        assertEquals(ChatPrompts.userBackgroundMessage(background), (captor.value[0] as SystemMessage).text)
        assertEquals(ChatPrompts.chatNotesMessage(notes), (captor.value[1] as SystemMessage).text)
        assertEquals(listOf("Try Heroes.", "secret question"), captor.value.drop(2).map { (it as AbstractMessage).text })
        val line = logEvents.list.map { it.formattedMessage }.single { it.contains("context") }
        assertTrue(line.contains("chat=$chatId context boundary=yes notes=2 noteChars=20 overlap=1 tail=1 skipped=7"), line)
        listOf("Loves Low.", "Try Heroes.", "secret question").forEach { assertFalse(line.contains(it), line) }
    }

    @Test
    fun `a chat without notes logs that it sends the whole history`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        startGeneration(userId, chatId, turnId, replies("ok"))
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "ok", ChatTurnStatus.COMPLETE))
            .thenReturn(true)
        val logger = LoggerFactory.getLogger(AssistantService::class.java) as Logger
        val logEvents = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(logEvents)

        try {
            StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
                .expectNextCount(2).verifyComplete()
        } finally {
            logger.detachAppender(logEvents)
        }

        val line = logEvents.list.map { it.formattedMessage }.single { it.contains("context") }
        assertTrue(line.contains("chat=$chatId context boundary=no notes=0 noteChars=0 overlap=0 tail=2 skipped=0"), line)
    }

    private fun startGeneration(userId: UUID, chatId: UUID, turnId: UUID, provider: Flux<ChatResponse>) {
        val streamResponseSpec = Mockito.mock(ChatClient.StreamResponseSpec::class.java)
        mockRequestChain()
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue("hi"), anyValue(), anyValue(), eqValue(false))).thenReturn(
            ChatTurnRequestResolution.StartGeneration(
                turn(userId, chatId, turnId, ChatTurnStatus.GENERATING),
                history(chatId, turnId),
            )
        )
        Mockito.`when`(requestSpec.stream()).thenReturn(streamResponseSpec)
        Mockito.`when`(streamResponseSpec.chatResponse()).thenReturn(provider)
    }

    @Test
    fun `a client leaving the stream does not stop the reply, which is saved COMPLETE`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val provider = Sinks.many().unicast().onBackpressureBuffer<String>()
        startGeneration(userId, chatId, turnId, provider.asFlux().map { ChatResponse(listOf(Generation(AssistantMessage(it)))) })
        Mockito.`when`(
            chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "Half and the rest", ChatTurnStatus.COMPLETE)
        ).thenReturn(true)

        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
            .then { provider.tryEmitNext("Half") }
            .expectNext(AssistantStreamEvent.AppendText("Half"))
            .thenCancel()
            .verify()
        provider.tryEmitNext(" and the rest")
        provider.tryEmitComplete()

        Mockito.verify(chatTurnService, Mockito.timeout(5_000))
            .finishGenerationAttempt(userId, chatId, turnId, 1, "Half and the rest", ChatTurnStatus.COMPLETE)
        Mockito.verify(chatTurnService, Mockito.never())
            .finishGenerationAttempt(userId, chatId, turnId, 1, "Half", ChatTurnStatus.PARTIAL)
    }

    @Test
    fun `canceling a turn that already finished leaves its generation alone`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val provider = Sinks.many().unicast().onBackpressureBuffer<String>()
        var providerCanceled = false
        startGeneration(
            userId, chatId, turnId,
            provider.asFlux().doOnCancel { providerCanceled = true }
                .map { ChatResponse(listOf(Generation(AssistantMessage(it)))) },
        )
        // the reply was saved COMPLETE just before Stop arrived; the stream has not sent done yet
        Mockito.`when`(chatTurnService.cancelTurn(userId, chatId, turnId))
            .thenReturn(turn(userId, chatId, turnId, ChatTurnStatus.COMPLETE))
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, "Done", ChatTurnStatus.COMPLETE))
            .thenReturn(true)

        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
            .expectSubscription()
            .then { assistantService.cancelTurn(userId, chatId, turnId) }
            .then {
                provider.tryEmitNext("Done")
                provider.tryEmitComplete()
            }
            .expectNext(AssistantStreamEvent.AppendText("Done"), AssistantStreamEvent.GenerationCompleted)
            .expectComplete()
            .verify(Duration.ofSeconds(5))

        assertFalse(providerCanceled)
    }

    @Test
    fun `canceling a turn stops its generation and ends its stream as canceled`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val providerCanceled = CountDownLatch(1)
        startGeneration(userId, chatId, turnId, Flux.never<ChatResponse>().doOnCancel { providerCanceled.countDown() })
        Mockito.`when`(chatTurnService.cancelTurn(userId, chatId, turnId))
            .thenReturn(turn(userId, chatId, turnId, ChatTurnStatus.CANCELED))

        StepVerifier.create(assistantService.streamReply(userId, chatId, turnId, "hi", noSearch).events)
            .expectSubscription()
            .then { assistantService.cancelTurn(userId, chatId, turnId) }
            .expectNext(AssistantStreamEvent.GenerationFailed(ChatTurnStatus.CANCELED))
            .expectComplete()
            .verify(Duration.ofSeconds(5))

        assertTrue(providerCanceled.await(5, TimeUnit.SECONDS))
    }
}

class ChatTurnServiceTest {

    private val store = Mockito.mock(ChatTurnStore::class.java)
    private val messages = Mockito.mock(ChatMessageRepository::class.java)
    private val executionPolicy = Mockito.mock(ChatTurnExecutionPolicy::class.java).also {
        Mockito.`when`(it.maxAttempts).thenReturn(3)
        Mockito.`when`(it.lease).thenReturn(Duration.ofSeconds(300))
    }
    private val chats = Mockito.mock(ChatRepository::class.java)
    private val service = ChatTurnService(store, messages, chats, executionPolicy, ChatContextProperties(), ChatTailProperties())

    @Test
    fun `missing or foreign chat is rejected before any turn lookup`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(false)

        assertFailsWith<NotFoundException> {
            service.resolveTurnRequest(userId, chatId, UUID.randomUUID(), "hello")
        }

        Mockito.verify(store).lockOwnedChat(userId, chatId)
        Mockito.verifyNoMoreInteractions(store)
        Mockito.verifyNoInteractions(messages)
    }

    @Test
    fun `first request reserves turn and saves exactly one turn-backed user message`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(null)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(null)
        Mockito.`when`(
            store.insert(
                anyValue(),
                anyValue(),
                anyValue(),
                anyValue(),
                anyValue(),
                Mockito.anyLong(),
                eqValue(false),
            )
        ).thenAnswer {
            generatingTurn(userId, chatId, it.getArgument(0), idempotencyKey, it.getArgument(4))
        }
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(emptyList())
        Mockito.`when`(messages.save(anyValue())).thenAnswer { it.getArgument<ChatMessageEntity>(0) }

        val result = assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveTurnRequest(userId, chatId, idempotencyKey, " exact ")
        )

        assertEquals(idempotencyKey, result.turn.idempotencyKey)
        assertEquals(" exact ", result.history.single().content)
        assertEquals(result.turn.id, result.history.single().turnId)
        Mockito.verify(messages, Mockito.times(1)).save(anyValue())
        Mockito.verify(chats).touchActivity(chatId, userId)
    }

    @Test
    fun `failed turn reservation does not persist the user message`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(null)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(null)
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(emptyList())
        Mockito.`when`(
            store.insert(anyValue(), anyValue(), anyValue(), anyValue(), anyValue(), Mockito.anyLong(), eqValue(false))
        ).thenReturn(null)

        assertFailsWith<InternalException> {
            service.resolveTurnRequest(userId, chatId, idempotencyKey, "hello")
        }

        Mockito.verify(messages, Mockito.never()).save(anyValue())
        Mockito.verifyNoInteractions(chats)
    }

    @Test
    fun `same key and exact content returns pending without another message`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(null)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(null)
        Mockito.`when`(store.insert(anyValue(), anyValue(), anyValue(), anyValue(), anyValue(), Mockito.anyLong(), eqValue(false)))
            .thenAnswer { generatingTurn(userId, chatId, it.getArgument(0), idempotencyKey, it.getArgument(4)) }
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(emptyList())
        Mockito.`when`(messages.save(anyValue())).thenAnswer { it.getArgument<ChatMessageEntity>(0) }
        val first = assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveTurnRequest(userId, chatId, idempotencyKey, "hi")
        )
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(first.turn)

        val replay = assertIs<ChatTurnRequestResolution.AlreadyGenerating>(
            service.resolveTurnRequest(userId, chatId, idempotencyKey, "hi")
        )

        assertSame(first.turn, replay.turn)
        Mockito.verify(store, Mockito.times(1))
            .insert(anyValue(), anyValue(), anyValue(), anyValue(), anyValue(), Mockito.anyLong(), eqValue(false))
        Mockito.verify(messages, Mockito.times(1)).save(anyValue())
        Mockito.verify(chats, Mockito.times(1)).touchActivity(chatId, userId)
    }

    @Test
    fun `same key with changed content is rejected`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(null)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(null)
        Mockito.`when`(store.insert(anyValue(), anyValue(), anyValue(), anyValue(), anyValue(), Mockito.anyLong(), eqValue(false)))
            .thenAnswer { generatingTurn(userId, chatId, it.getArgument(0), idempotencyKey, it.getArgument(4)) }
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(emptyList())
        Mockito.`when`(messages.save(anyValue())).thenAnswer { it.getArgument<ChatMessageEntity>(0) }
        val first = assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveTurnRequest(userId, chatId, idempotencyKey, "hi")
        )
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(first.turn)

        assertFailsWith<IdempotencyKeyReusedException> {
            service.resolveTurnRequest(userId, chatId, idempotencyKey, "changed")
        }
    }

    @Test
    fun `different key is rejected while another turn is generating`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val active = generatingTurn(
            userId,
            chatId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            RequestFingerprint.from(ByteArray(32) { 2 }),
        )
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(null)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(active)

        assertFailsWith<ChatTurnAlreadyGeneratingException> {
            service.resolveTurnRequest(userId, chatId, idempotencyKey, "next")
        }
        Mockito.verifyNoInteractions(messages)
    }

    @Test
    fun `expired same-key turn is reclaimed with the next fenced attempt`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val fingerprint = RequestFingerprint.from(ByteArray(32) { 3 })
        val expired = generatingTurn(userId, chatId, turnId, idempotencyKey, fingerprint, retryAfterMs = 0)
        val claimed = expired.copy(attempt = 2, retryAfterMs = 300_000)
        val userMessage = ChatMessageEntity(
            chatId,
            ChatMessageRole.USER,
            "hi",
            ChatMessageStatus.COMPLETE,
            turnId,
        )
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(expired)
        Mockito.`when`(store.claimExpired(turnId, userId, chatId, 1, 3, 300_000)).thenReturn(claimed)
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(listOf(userMessage))

        // The stored fingerprint must match the service's canonical representation, so capture it
        // from an initial reservation rather than duplicating that implementation in this test.
        val freshKey = UUID.randomUUID()
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, freshKey)).thenReturn(null)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(null)
        Mockito.`when`(store.insert(anyValue(), anyValue(), anyValue(), anyValue(), anyValue(), Mockito.anyLong(), eqValue(false)))
            .thenAnswer { generatingTurn(userId, chatId, it.getArgument(0), freshKey, it.getArgument(4)) }
        Mockito.`when`(messages.save(anyValue())).thenAnswer { it.getArgument<ChatMessageEntity>(0) }
        val canonical = assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveTurnRequest(userId, chatId, freshKey, "hi")
        ).turn
        val matchingExpired = expired.copy(requestFingerprint = canonical.requestFingerprint)
        val matchingClaimed = claimed.copy(requestFingerprint = canonical.requestFingerprint)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(matchingExpired)
        Mockito.`when`(store.claimExpired(turnId, userId, chatId, 1, 3, 300_000)).thenReturn(matchingClaimed)

        val result = assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveTurnRequest(userId, chatId, idempotencyKey, "hi")
        )

        assertEquals(2, result.turn.attempt)
        assertSame(userMessage, result.history.single())
    }

    @Test
    fun `a reclaimed turn is cut by the chat's notes too`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val fingerprint = RequestFingerprint.from(ByteArray(32) { 3 })
        val expired = generatingTurn(userId, chatId, turnId, idempotencyKey, fingerprint, retryAfterMs = 0)
        val claimed = expired.copy(attempt = 2, retryAfterMs = 300_000)
        val userMessage = ChatMessageEntity(
            chatId,
            ChatMessageRole.USER,
            "hi",
            ChatMessageStatus.COMPLETE,
            turnId,
        )
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(expired)
        Mockito.`when`(store.claimExpired(turnId, userId, chatId, 1, 3, 300_000)).thenReturn(claimed)
        val early = ChatMessageEntity(chatId, ChatMessageRole.USER, "early", ChatMessageStatus.COMPLETE)
        val boundary = ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "boundary", ChatMessageStatus.COMPLETE)
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(listOf(early, boundary, userMessage))
        val note = ChatContextNote(UUID.randomUUID(), "Main", "body", true)

        // The stored fingerprint must match the service's canonical representation, so capture it
        // from an initial reservation rather than duplicating that implementation in this test.
        val freshKey = UUID.randomUUID()
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, freshKey)).thenReturn(null)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(null)
        Mockito.`when`(store.insert(anyValue(), anyValue(), anyValue(), anyValue(), anyValue(), Mockito.anyLong(), eqValue(false)))
            .thenAnswer { generatingTurn(userId, chatId, it.getArgument(0), freshKey, it.getArgument(4)) }
        Mockito.`when`(messages.save(anyValue())).thenAnswer { it.getArgument<ChatMessageEntity>(0) }
        val canonical = assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveTurnRequest(userId, chatId, freshKey, "hi")
        ).turn
        val matchingExpired = expired.copy(requestFingerprint = canonical.requestFingerprint)
        val matchingClaimed = claimed.copy(requestFingerprint = canonical.requestFingerprint)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(matchingExpired)
        Mockito.`when`(store.claimExpired(turnId, userId, chatId, 1, 3, 300_000)).thenReturn(matchingClaimed)

        val result = assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveTurnRequest(userId, chatId, idempotencyKey, "hi", context = { ChatContext(boundary.id, listOf(note)) })
        )

        assertEquals(2, result.turn.attempt)
        assertEquals(listOf(early, boundary, userMessage), result.history)
        assertEquals(ChatHistoryCut(listOf(note), overlap = 2, skipped = 0), result.cut)
    }

    @Test
    fun `expired claim reloads a turn concurrently completed by the original attempt`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val canonicalKey = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, canonicalKey)).thenReturn(null)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(null)
        Mockito.`when`(store.insert(anyValue(), anyValue(), anyValue(), anyValue(), anyValue(), Mockito.anyLong(), eqValue(false)))
            .thenAnswer {
                generatingTurn(userId, chatId, it.getArgument(0), canonicalKey, it.getArgument(4))
            }
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(emptyList())
        Mockito.`when`(messages.save(anyValue())).thenAnswer { it.getArgument<ChatMessageEntity>(0) }
        val fingerprint = assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveTurnRequest(userId, chatId, canonicalKey, "hi")
        ).turn.requestFingerprint

        val expired = generatingTurn(
            userId,
            chatId,
            turnId,
            idempotencyKey,
            fingerprint,
            retryAfterMs = 0,
        )
        val completed = expired.copy(
            status = ChatTurnStatus.COMPLETE,
            leaseUntil = null,
            retryAfterMs = 0,
        )
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, idempotencyKey)).thenReturn(expired)
        Mockito.`when`(store.claimExpired(turnId, userId, chatId, 1, 3, 300_000)).thenReturn(null)
        Mockito.`when`(store.findById(userId, turnId)).thenReturn(completed)

        val result = assertIs<ChatTurnRequestResolution.AlreadyFinished>(
            service.resolveTurnRequest(userId, chatId, idempotencyKey, "hi")
        )

        assertSame(completed, result.turn)
    }

    @Test
    fun `finalization saves assistant only when the fenced transition wins`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        Mockito.`when`(
            store.transitionToTerminal(turnId, userId, chatId, 2, ChatTurnStatus.COMPLETE)
        ).thenReturn(false, true)
        Mockito.`when`(messages.save(anyValue())).thenAnswer { it.getArgument<ChatMessageEntity>(0) }

        assertEquals(
            false,
            service.finishGenerationAttempt(userId, chatId, turnId, 2, "old", ChatTurnStatus.COMPLETE),
        )
        Mockito.verifyNoInteractions(messages)

        assertEquals(
            true,
            service.finishGenerationAttempt(userId, chatId, turnId, 2, "answer", ChatTurnStatus.COMPLETE),
        )
        val saved = captorFor<ChatMessageEntity>(ChatMessageEntity::class.java)
        Mockito.verify(messages).save(saved.captureValue())
        assertEquals(turnId, saved.value.turnId)
        assertEquals("answer", saved.value.content)
        assertEquals(ChatMessageStatus.COMPLETE, saved.value.status)
    }

    @Test
    fun `lockChatForDeletion locks an owned chat without a generating turn`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)

        service.lockChatForDeletion(userId, chatId)

        Mockito.verify(store).lockOwnedChat(userId, chatId)
        Mockito.verify(store).findGenerating(userId, chatId)
    }

    @Test
    fun `lockChatForDeletion hides a missing or foreign chat behind not found`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(false)

        assertFailsWith<NotFoundException> { service.lockChatForDeletion(userId, chatId) }
        Mockito.verify(store).lockOwnedChat(userId, chatId)
        Mockito.verifyNoMoreInteractions(store)
    }

    @Test
    fun `lockChatForDeletion rejects a chat whose turn is generating under a live lease`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(
            generatingTurn(
                userId,
                chatId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                RequestFingerprint.from(ByteArray(32)),
                retryAfterMs = 5_000
            )
        )

        assertFailsWith<ChatTurnAlreadyGeneratingException> { service.lockChatForDeletion(userId, chatId) }
    }

    @Test
    fun `lockChatForDeletion allows a generating turn whose lease has expired`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(
            generatingTurn(
                userId,
                chatId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                RequestFingerprint.from(ByteArray(32)),
                retryAfterMs = 0
            )
        )

        service.lockChatForDeletion(userId, chatId)
    }

    private fun finishedTurn(userId: UUID, chatId: UUID, turnId: UUID, status: ChatTurnStatus, attempt: Int = 1) =
        ChatTurn(
            id = turnId,
            userId = userId,
            chatId = chatId,
            idempotencyKey = UUID.randomUUID(),
            requestFingerprint = RequestFingerprint.from(ByteArray(32) { 2 }),
            status = status,
            attempt = attempt,
            leaseUntil = null,
            retryAfterMs = 0,
        )

    /** Replies a retry handed to the facade to release, in order. */
    private val released = mutableListOf<UUID>()

    /** A finished turn whose [reply] is the chat's latest message, as a retry finds it. */
    private fun retryable(userId: UUID, chatId: UUID, turnId: UUID, reply: ChatMessageEntity): ChatTurn {
        val turn = finishedTurn(userId, chatId, turnId, ChatTurnStatus.valueOf(reply.status.name))
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findById(userId, turnId)).thenReturn(turn)
        Mockito.`when`(messages.findByTurnIdAndRole(turnId, ChatMessageRole.ASSISTANT)).thenReturn(reply)
        Mockito.`when`(messages.findLatestMessageId(chatId)).thenReturn(reply.id)
        return turn
    }

    @Test
    fun `retry restarts a failed latest reply as the next attempt and drops the failed message`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val user = ChatMessageEntity(chatId, ChatMessageRole.USER, "hi", ChatMessageStatus.COMPLETE, turnId)
        val failed = ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "", ChatMessageStatus.FAILED, turnId)
        val turn = retryable(userId, chatId, turnId, failed)
        val restarted = generatingTurn(userId, chatId, turnId, turn.idempotencyKey, turn.requestFingerprint, attempt = 2)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(null)
        Mockito.`when`(store.restartFinished(turnId, userId, chatId, 300_000)).thenReturn(restarted)
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(listOf(user))

        val start = assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveRetryRequest(userId, chatId, turnId, failed.id, beforeReplace = released::add)
        )

        assertSame(restarted, start.turn)
        assertEquals(listOf(user), start.history)
        assertEquals(listOf(failed.id), released)
        Mockito.verify(messages).delete(failed)
        Mockito.verify(messages, Mockito.never()).save(anyValue())
        Mockito.verifyNoInteractions(chats)
    }

    @Test
    fun `a retry reads the chat's notes after the boundary left the replaced reply, and keeps its question`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val early = ChatMessageEntity(chatId, ChatMessageRole.USER, "early", ChatMessageStatus.COMPLETE)
        val user = ChatMessageEntity(chatId, ChatMessageRole.USER, "hi", ChatMessageStatus.COMPLETE, turnId)
        val failed = ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "", ChatMessageStatus.FAILED, turnId)
        val turn = retryable(userId, chatId, turnId, failed)
        val restarted = generatingTurn(userId, chatId, turnId, turn.idempotencyKey, turn.requestFingerprint, attempt = 2)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(null)
        Mockito.`when`(store.restartFinished(turnId, userId, chatId, 300_000)).thenReturn(restarted)
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(listOf(early, user))
        val note = ChatContextNote(UUID.randomUUID(), "Main", "body", true)
        val events = mutableListOf<String>()

        val start = assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveRetryRequest(
                userId, chatId, turnId, failed.id,
                context = { events += "context"; ChatContext(user.id, listOf(note)) },
                beforeReplace = { events += "release" },
            )
        )

        assertEquals(listOf("release", "context"), events)
        assertEquals(listOf(early, user), start.history)
        assertEquals(ChatHistoryCut(listOf(note), overlap = 1, skipped = 0), start.cut)
    }

    @Test
    fun `a boundary missing from the chat's messages sends the whole history without notes`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val key = UUID.randomUUID()
        val earlier = ChatMessageEntity(chatId, ChatMessageRole.USER, "earlier", ChatMessageStatus.COMPLETE)
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findByIdempotencyKey(userId, chatId, key)).thenReturn(null)
        Mockito.`when`(store.findGenerating(userId, chatId)).thenReturn(null)
        Mockito.`when`(store.insert(anyValue(), anyValue(), anyValue(), anyValue(), anyValue(), Mockito.anyLong(), eqValue(false)))
            .thenAnswer { generatingTurn(userId, chatId, it.getArgument(0), key, it.getArgument(4)) }
        Mockito.`when`(messages.save(anyValue())).thenAnswer { it.getArgument<ChatMessageEntity>(0) }
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(listOf(earlier))
        val note = ChatContextNote(UUID.randomUUID(), "Main", "body", true)
        val boundaryId = UUID.randomUUID()
        val logger = LoggerFactory.getLogger(ChatTurnService::class.java) as Logger
        val logEvents = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(logEvents)

        val start = try {
            assertIs<ChatTurnRequestResolution.StartGeneration>(
                service.resolveTurnRequest(userId, chatId, key, "hi", context = { ChatContext(boundaryId, listOf(note)) })
            )
        } finally {
            logger.detachAppender(logEvents)
        }

        assertEquals(listOf("earlier", "hi"), start.history.map { it.content })
        assertEquals(null, start.cut)
        val warning = logEvents.list.single { it.level == Level.WARN }.formattedMessage
        assertTrue(warning.contains("chat=$chatId") && warning.contains("boundary=$boundaryId"), warning)
    }

    @Test
    fun `retry restarts an interrupted reply too`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val user = ChatMessageEntity(chatId, ChatMessageRole.USER, "hi", ChatMessageStatus.COMPLETE, turnId)
        val partial = ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "Hal", ChatMessageStatus.PARTIAL, turnId)
        val turn = retryable(userId, chatId, turnId, partial)
        val restarted = generatingTurn(userId, chatId, turnId, turn.idempotencyKey, turn.requestFingerprint, attempt = 2)
        Mockito.`when`(store.restartFinished(turnId, userId, chatId, 300_000)).thenReturn(restarted)
        Mockito.`when`(messages.findByChatIdOrderByCreatedAtAscIdAsc(chatId)).thenReturn(listOf(user))

        assertIs<ChatTurnRequestResolution.StartGeneration>(
            service.resolveRetryRequest(userId, chatId, turnId, partial.id, beforeReplace = released::add)
        )
        Mockito.verify(messages).delete(partial)
    }

    @Test
    fun `retry of a completed, stopped or earlier reply is rejected`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        for (status in listOf(ChatMessageStatus.COMPLETE, ChatMessageStatus.CANCELED)) {
            val turnId = UUID.randomUUID()
            val reply = ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "x", status, turnId)
            retryable(userId, chatId, turnId, reply)

            assertFailsWith<ChatReplyNotRetryableException> {
                service.resolveRetryRequest(userId, chatId, turnId, reply.id, beforeReplace = released::add)
            }
        }
        val turnId = UUID.randomUUID()
        val earlier = ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "", ChatMessageStatus.FAILED, turnId)
        retryable(userId, chatId, turnId, earlier)
        Mockito.`when`(messages.findLatestMessageId(chatId)).thenReturn(UUID.randomUUID())

        assertFailsWith<ChatReplyNotRetryableException> {
            service.resolveRetryRequest(userId, chatId, turnId, earlier.id, beforeReplace = released::add)
        }
        Mockito.verify(store, Mockito.never()).restartFinished(anyValue(), anyValue(), anyValue(), Mockito.anyLong())
        Mockito.verify(messages, Mockito.never()).delete(anyValue())
        assertEquals(emptyList(), released)
    }

    @Test
    fun `a repeated retry replays the turn instead of generating again`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val failed = ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "", ChatMessageStatus.FAILED, turnId)
        val newReply = ChatMessageEntity(chatId, ChatMessageRole.ASSISTANT, "ok", ChatMessageStatus.COMPLETE, turnId)
        retryable(userId, chatId, turnId, newReply)

        // the first retry already replaced the failed reply with a new one
        val replay = assertIs<ChatTurnRequestResolution.AlreadyFinished>(
            service.resolveRetryRequest(userId, chatId, turnId, failed.id, beforeReplace = released::add)
        )

        assertEquals(ChatTurnStatus.COMPLETE, replay.turn.status)
        assertEquals(emptyList(), released)
        Mockito.verify(store, Mockito.never()).restartFinished(anyValue(), anyValue(), anyValue(), Mockito.anyLong())
    }

    @Test
    fun `a retry while the turn is still generating returns pending`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        val generating = generatingTurn(userId, chatId, turnId, UUID.randomUUID(), RequestFingerprint.from(ByteArray(32)))
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findById(userId, turnId)).thenReturn(generating)

        val pending = assertIs<ChatTurnRequestResolution.AlreadyGenerating>(
            service.resolveRetryRequest(userId, chatId, turnId, UUID.randomUUID(), beforeReplace = released::add)
        )

        assertSame(generating, pending.turn)
    }

    @Test
    fun `a retry of a missing, foreign or other chat's turn is not found`() {
        val userId = UUID.randomUUID()
        val chatId = UUID.randomUUID()
        val turnId = UUID.randomUUID()
        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(false)
        assertFailsWith<NotFoundException> { service.resolveRetryRequest(userId, chatId, turnId, UUID.randomUUID(), beforeReplace = released::add) }

        Mockito.`when`(store.lockOwnedChat(userId, chatId)).thenReturn(true)
        Mockito.`when`(store.findById(userId, turnId)).thenReturn(null)
        assertFailsWith<NotFoundException> { service.resolveRetryRequest(userId, chatId, turnId, UUID.randomUUID(), beforeReplace = released::add) }

        Mockito.`when`(store.findById(userId, turnId))
            .thenReturn(finishedTurn(userId, UUID.randomUUID(), turnId, ChatTurnStatus.FAILED))
        assertFailsWith<NotFoundException> { service.resolveRetryRequest(userId, chatId, turnId, UUID.randomUUID(), beforeReplace = released::add) }
    }

    private fun generatingTurn(
        userId: UUID,
        chatId: UUID,
        turnId: UUID,
        idempotencyKey: UUID,
        fingerprint: RequestFingerprint,
        attempt: Int = 1,
        retryAfterMs: Long = 300_000,
    ) = ChatTurn(
        id = turnId,
        userId = userId,
        chatId = chatId,
        idempotencyKey = idempotencyKey,
        requestFingerprint = fingerprint,
        status = ChatTurnStatus.GENERATING,
        attempt = attempt,
        leaseUntil = Instant.now().plusMillis(retryAfterMs),
        retryAfterMs = retryAfterMs,
    )
}
