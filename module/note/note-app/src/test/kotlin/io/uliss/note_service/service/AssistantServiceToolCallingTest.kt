package io.uliss.note_service.service

import dev.openfeature.sdk.Client
import dev.openfeature.sdk.ImmutableContext
import io.uliss.featureflags.FeatureFlagKeys
import io.uliss.note_service.anyValue
import io.uliss.note_service.captorFor
import io.uliss.note_service.captureValue
import io.uliss.note_service.dto.internal.AssistantActivity
import io.uliss.note_service.eqValue
import io.uliss.note_service.dto.internal.AssistantStreamEvent
import io.uliss.note_service.dto.internal.ChatTurnRequestResolution
import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.dto.internal.WebSearchSource
import io.uliss.note_service.model.ChatMessageEntity
import io.uliss.note_service.model.ChatMessageRole
import io.uliss.note_service.model.ChatMessageStatus
import io.uliss.note_service.model.projection.ChatTurn
import io.uliss.note_service.model.projection.ChatTurnStatus
import io.uliss.note_service.model.projection.RequestFingerprint
import io.uliss.note_service.repository.RetrievedChunk
import io.uliss.note_service.service.tool.NoteSearch
import io.uliss.note_service.service.tool.NotesSearchProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mockito
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import reactor.core.publisher.Flux
import reactor.test.StepVerifier
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs [AssistantService] through a real [ChatClient], so Spring AI's tool-calling loop invokes the notes search. */
class AssistantServiceToolCallingTest {

    /** Asks for one notes search, then answers with the tool result it got back; with [endless], never stops asking. */
    private class SearchingModel(
        private val endless: Boolean = false,
        private val toolName: String = "searchNotes",
        private val answer: String? = null,
        private val subsequentTools: List<String> = emptyList(),
        private val failAfterAnswer: Boolean = false,
    ) : ChatModel {
        val prompts = mutableListOf<Prompt>()

        override fun call(prompt: Prompt): ChatResponse = error("the assistant streams")

        /** The ChatClient builds every request from these, as from the real OpenAI model's options. */
        override fun getOptions(): ChatOptions = OpenAiResponsesChatOptions.builder().build()

        override fun stream(prompt: Prompt): Flux<ChatResponse> {
            prompts += prompt
            val toolResponses = prompt.instructions.filterIsInstance<ToolResponseMessage>()
            val nextTool = if (toolResponses.isEmpty() || endless) toolName else subsequentTools.getOrNull(toolResponses.size - 1)
            val message = if (nextTool != null) {
                AssistantMessage.builder()
                    .content("")
                    .toolCalls(
                        listOf(
                            AssistantMessage.ToolCall("call-${prompts.size}", "function", nextTool, """{"query":"music"}"""),
                        ),
                    )
                    .build()
            } else {
                AssistantMessage(answer ?: ("Seen: " + toolResponses.last().responses.single().responseData))
            }
            val response = Flux.just(ChatResponse(listOf(Generation(message))))
            return if (nextTool == null && failAfterAnswer) {
                response.concatWith(Flux.error(IllegalStateException("Provider stream interrupted")))
            } else {
                response
            }
        }
    }

    private val chatTurnService = Mockito.mock(ChatTurnService::class.java)
    private val webSearch = Mockito.mock(OpenAiWebSearch::class.java)
    private val model = SearchingModel()
    private val featureFlags = Mockito.mock(Client::class.java)

    private fun assistantService(model: ChatModel) = AssistantService(
        ChatClient.builder(model).build(),
        chatTurnService,
        AssistantProperties(reasoningEffort = "low", verbosity = "low"),
        NotesSearchProperties(topK = 3, minSimilarity = 0.6, maxCallsPerTurn = 3),
        webSearch,
        featureFlags,
    )

    private val userId = UUID.randomUUID()
    private val chatId = UUID.randomUUID()
    private val turnId = UUID.randomUUID()

    private fun enableWebSearch() {
        Mockito.`when`(
            featureFlags.getBooleanValue(eqValue(FeatureFlagKeys.CHAT_WEB_SEARCH), eqValue(false), anyValue<ImmutableContext>()),
        ).thenAnswer { it.getArgument<ImmutableContext>(2).targetingKey == userId.toString() }
    }

    @Test
    fun `a model that keeps searching past the limit ends the turn instead of looping`() {
        val endless = SearchingModel(endless = true)
        val turn = startTurn()
        Mockito.`when`(
            chatTurnService.finishGenerationAttempt(
                eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue(1),
                anyValue(), eqValue(ChatTurnStatus.FAILED), Mockito.isNull(),
            ),
        ).thenReturn(true)
        var searches = 0

        val events = assistantService(endless)
            .streamReply(userId, chatId, turnId, "What music do I like?", { _, _, _ -> searches++; emptyList() })
            .events

        StepVerifier.create(events.filter { it !is AssistantStreamEvent.Activity }).verifyError()
        assertEquals(3, searches)
        // Three searches, one refused call, one call that ends the loop.
        assertEquals(5, endless.prompts.size)
        Mockito.verify(chatTurnService, Mockito.times(4)).extendLease(turn)
    }

    private fun startTurn(webSearchRequested: Boolean = false): ChatTurn {
        val turn = ChatTurn(
            id = turnId,
            userId = userId,
            chatId = chatId,
            idempotencyKey = turnId,
            requestFingerprint = RequestFingerprint.from(ByteArray(32) { 1 }),
            status = ChatTurnStatus.GENERATING,
            attempt = 1,
            leaseUntil = Instant.now().plusSeconds(60),
            retryAfterMs = 60_000,
            webSearchRequested = webSearchRequested,
        )
        val history = listOf(
            ChatMessageEntity(chatId, ChatMessageRole.USER, "What music do I like?", ChatMessageStatus.COMPLETE, turnId),
        )
        Mockito.`when`(chatTurnService.resolveTurnRequest(eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue("What music do I like?"), anyValue(), anyValue(), eqValue(webSearchRequested)))
            .thenReturn(ChatTurnRequestResolution.StartGeneration(turn, history))
        Mockito.`when`(chatTurnService.extendLease(turn)).thenReturn(true)
        return turn
    }

    @ParameterizedTest
    @CsvSource("false,false,false", "false,true,true", "true,false,true", "true,true,true")
    fun `notes search works independently of web search availability`(
        webSearchRequested: Boolean,
        webSearchFlag: Boolean,
        expectedWebSearch: Boolean,
    ) {
        startTurn(webSearchRequested)
        if (webSearchFlag) enableWebSearch()
        Mockito.`when`(
            chatTurnService.finishGenerationAttempt(
                eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue(1),
                anyValue(), eqValue(ChatTurnStatus.COMPLETE), Mockito.isNull(),
            ),
        ).thenReturn(true)
        val searches = mutableListOf<Triple<String, Int, Double>>()
        val search = NoteSearch { query, limit, minSimilarity ->
            searches += Triple(query, limit, minSimilarity)
            listOf(RetrievedChunk(UUID.randomUUID(), 0, "Loves Satori.", 0.9, "Satori", Instant.EPOCH))
        }

        val events = assistantService(model).streamReply(
            userId, chatId, turnId, "What music do I like?", search, webSearchRequested = webSearchRequested,
        ).events

        StepVerifier.create(events)
            .expectNext(
                AssistantStreamEvent.Activity(AssistantActivity.SEARCHING_NOTES),
                AssistantStreamEvent.Activity(AssistantActivity.THINKING),
            )
            .assertNext { event ->
                val text = (event as AssistantStreamEvent.AppendText).text
                assertTrue(text.startsWith("Seen: "))
                assertTrue(text.contains("Loves Satori."))
            }
            .expectNext(AssistantStreamEvent.GenerationCompleted)
            .verifyComplete()

        assertEquals(listOf(Triple("music", 3, 0.6)), searches)
        assertEquals(2, model.prompts.size)
        model.prompts.forEach { prompt ->
            val options = prompt.options as ToolCallingChatOptions
            val expectedTools = if (expectedWebSearch) listOf("searchNotes", "searchWeb") else listOf("searchNotes")
            assertEquals(expectedTools, options.toolCallbacks?.map { it.toolDefinition.name() })
            assertEquals(expectedWebSearch, prompt.instructions.any { "Public web search:" in it.text.orEmpty() })
            assertEquals(chatId.toString(), (prompt.options as OpenAiResponsesChatOptions).promptCacheKey)
        }
        val saved = captorFor<String>(String::class.java)
        Mockito.verify(chatTurnService).finishGenerationAttempt(
            eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue(1),
            saved.captureValue(), eqValue(ChatTurnStatus.COMPLETE), Mockito.isNull(),
        )
        assertTrue(saved.value.startsWith("Seen: "))
        Mockito.verifyNoInteractions(webSearch)
    }

    @Test
    fun `web search runs inside the tool loop and cited sources become durable links`() {
        startTurn(webSearchRequested = true)
        val answer = "Satori came out in 1971 [1][web-source-1]."
        val displayed = "Satori came out in 1971 [1](<https://catalog.example/satori>)."
        enableWebSearch()
        val webModel = SearchingModel(toolName = "searchWeb", answer = answer)
        val sources = listOf(WebSearchSource("Catalog", "https://catalog.example/satori"))
        val evidence = WebSearchEvidence("Satori came out in 1971.", sources, Instant.EPOCH)
        Mockito.`when`(webSearch.find("music")).thenReturn(evidence)
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, displayed, ChatTurnStatus.COMPLETE, evidence))
            .thenReturn(true)

        StepVerifier.create(assistantService(webModel).streamReply(userId, chatId, turnId, "What music do I like?", { _, _, _ ->
            error("Unexpected notes search")
        }, webSearchRequested = true).events)
            .expectNext(
                AssistantStreamEvent.Activity(AssistantActivity.SEARCHING_WEB),
                AssistantStreamEvent.Activity(AssistantActivity.THINKING),
                AssistantStreamEvent.AppendText(displayed),
                AssistantStreamEvent.GenerationCompleted,
            )
            .verifyComplete()

        Mockito.verify(webSearch).find("music")
        val toolResponse = webModel.prompts.last().instructions.filterIsInstance<ToolResponseMessage>().last()
        assertTrue(toolResponse.responses.single().responseData.contains("Satori came out in 1971."))
        Mockito.verify(chatTurnService).finishGenerationAttempt(userId, chatId, turnId, 1, displayed, ChatTurnStatus.COMPLETE, evidence)
    }

    @Test
    fun `notes rounds do not restore the web search budget`() {
        startTurn(webSearchRequested = true)
        enableWebSearch()
        val webModel = SearchingModel(toolName = "searchWeb", subsequentTools = listOf("searchNotes", "searchWeb"))
        var notesCalls = 0
        Mockito.`when`(chatTurnService.finishGenerationAttempt(
            eqValue(userId), eqValue(chatId), eqValue(turnId), eqValue(1), anyValue(),
            eqValue(ChatTurnStatus.COMPLETE), Mockito.isNull(),
        )).thenReturn(true)

        val reply = assistantService(webModel).streamReply(userId, chatId, turnId, "What music do I like?", { _, _, _ ->
            notesCalls += 1
            emptyList()
        }, webSearchRequested = true)
        StepVerifier.create(reply.events.filter { it !is AssistantStreamEvent.Activity })
            .assertNext { event -> assertTrue((event as AssistantStreamEvent.AppendText).text.contains("search limit")) }
            .expectNext(AssistantStreamEvent.GenerationCompleted)
            .verifyComplete()

        Mockito.verify(webSearch).find("music")
        assertEquals(1, notesCalls)
        assertEquals(4, webModel.prompts.size)
    }

    @Test
    fun `a reply interrupted after a web citation keeps its resolved link`() {
        startTurn(webSearchRequested = true)
        enableWebSearch()
        val webModel = SearchingModel(toolName = "searchWeb", answer = "Satori [1][web-source-1]", failAfterAnswer = true)
        val displayed = "Satori [1](<https://catalog.example/satori>)"
        val evidence = WebSearchEvidence(
            "The album is Satori.", listOf(WebSearchSource("Catalog", "https://catalog.example/satori")), Instant.EPOCH,
        )
        Mockito.`when`(webSearch.find("music")).thenReturn(evidence)
        Mockito.`when`(chatTurnService.finishGenerationAttempt(userId, chatId, turnId, 1, displayed, ChatTurnStatus.PARTIAL))
            .thenReturn(true)

        val reply = assistantService(webModel).streamReply(userId, chatId, turnId, "What music do I like?", { _, _, _ -> emptyList() }, webSearchRequested = true)
        StepVerifier.create(reply.events.filter { it !is AssistantStreamEvent.Activity })
            .expectNext(AssistantStreamEvent.AppendText(displayed))
            .verifyError(IllegalStateException::class.java)

        Mockito.verify(chatTurnService).finishGenerationAttempt(userId, chatId, turnId, 1, displayed, ChatTurnStatus.PARTIAL)
    }
}
