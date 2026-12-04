package io.uliss.note_service.config

import com.openai.errors.OpenAIIoException
import com.sun.net.httpserver.HttpServer
import io.uliss.note_service.dto.internal.NoteAddendumDraft
import io.uliss.note_service.dto.internal.NoteBodyDraft
import io.uliss.note_service.dto.internal.NoteDraft
import io.uliss.note_service.dto.internal.WebSearchSource
import io.uliss.note_service.repository.RetrievedChunk
import io.uliss.note_service.service.OpenAiWebSearch
import io.uliss.note_service.service.tool.NotesSearchProperties
import io.uliss.note_service.service.tool.NotesSearchTool
import io.uliss.note_service.util.WebSearchReferences
import org.junit.jupiter.api.Test
import org.springframework.ai.audio.transcription.TranscriptionModel
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.embedding.EmbeddingModel
import org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
import org.springframework.ai.model.openai.autoconfigure.OpenAiCommonProperties
import org.springframework.ai.model.openai.autoconfigure.OpenAiConnectionDetails
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration
import org.springframework.ai.model.openai.autoconfigure.OpenAiResponsesChatAutoConfiguration
import org.springframework.ai.model.openai.autoconfigure.OpenAiResponsesChatProperties
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration
import org.springframework.ai.openai.OpenAiAudioTranscriptionModel
import org.springframework.ai.openai.OpenAiEmbeddingModel
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import org.springframework.ai.openai.responses.OpenAiResponsesMetadata
import org.springframework.ai.chat.metadata.FinishReasonCategory
import org.springframework.ai.openai.responses.OpenAiResponsesException
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.core.io.FileSystemResource
import reactor.test.StepVerifier
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OpenAiResponsesContractTest {

    private val json = JsonMapper.builder().build()
    private val contextRunner = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                ToolCallingAutoConfiguration::class.java,
                OpenAiChatAutoConfiguration::class.java,
                OpenAiResponsesChatAutoConfiguration::class.java,
                OpenAiEmbeddingAutoConfiguration::class.java,
                OpenAiAudioTranscriptionAutoConfiguration::class.java,
            )
        )
        .withInitializer { context ->
            YamlPropertySourceLoader()
                .load("note defaults", FileSystemResource("src/main/resources/application.yaml"))
                .forEach { context.environment.propertySources.addLast(it) }
        }
        .withPropertyValues("spring.ai.openai.api-key=test")

    @Test
    fun `the application selects the Responses model for text and preserves the other model types`() {
        contextRunner.run { context ->
            assertIs<OpenAiResponsesChatModel>(context.getBean(ChatModel::class.java))
            assertIs<OpenAiEmbeddingModel>(context.getBean(EmbeddingModel::class.java))
            assertIs<OpenAiAudioTranscriptionModel>(context.getBean(TranscriptionModel::class.java))
        }
    }

    @Test
    fun `the Responses stream relays notes search results and emits text and cached token usage`() {
        val toolCall = json.readTree(
            """{"type":"function_call","id":"fc_test","call_id":"call_test","name":"searchNotes","arguments":"{\"query\":\"music\"}","status":"completed"}"""
        )
        val searchRequested = sse(
            event("response.created", 0, "response" to response("resp_search", emptyList())),
            event("response.output_item.done", 1, "output_index" to 0, "item" to toolCall),
            event("response.completed", 2, "response" to response("resp_search", listOf(toolCall))),
        )
        val message = outputMessage("I found Satori.")
        val answer = sse(
            event("response.created", 0, "response" to response("resp_answer", emptyList())),
            event("response.output_text.delta", 1, "item_id" to "msg_test", "output_index" to 0, "content_index" to 0, "delta" to "I found"),
            event("response.output_text.delta", 2, "item_id" to "msg_test", "output_index" to 0, "content_index" to 0, "delta" to " Satori."),
            event("response.output_item.done", 3, "output_index" to 0, "item" to message),
            event("response.completed", 4, "response" to response("resp_answer", listOf(message))),
        )

        withResponses("text/event-stream", listOf(searchRequested, answer)) { client, requests ->
            val tool = NotesSearchTool(
                chatId = UUID.randomUUID(),
                search = { query, _, _ ->
                    assertEquals("music", query)
                    listOf(RetrievedChunk(UUID.randomUUID(), 0, "Loves Satori.", 0.9, "Satori", Instant.EPOCH))
                },
                properties = NotesSearchProperties(topK = 3, minSimilarity = 0.6, maxCallsPerTurn = 3),
                keepLease = { true },
                onSearchStarted = {},
                onSearchFinished = {},
            )
            val chunks = client.prompt()
                .system("Reply about the user's notes.")
                .messages(SystemMessage("The user likes music."))
                .user("What music do I like?")
                .tools(tool)
                .options(
                    OpenAiResponsesChatOptions.builder().reasoningEffort("none").verbosity("low").promptCacheKey("chat-test")
                )
                .stream()
                .chatResponse()
                .collectList()
                .block(Duration.ofSeconds(10))
            val responses = assertNotNull(chunks)
            assertEquals(
                FinishReasonCategory.COMPLETED,
                responses.mapNotNull { it.result?.metadata?.finishReasonCategory }
                    .last { it != FinishReasonCategory.UNSPECIFIED },
            )
            assertEquals(
                listOf("I found", " Satori."),
                responses.mapNotNull { it.result?.output?.text?.takeIf(String::isNotEmpty) },
            )
            val usage = responses.last().metadata.usage
            assertEquals(24, usage.promptTokens)
            // The advisor aggregates prompt and completion counts but keeps the current round's cache count.
            assertEquals(4L, usage.cacheReadInputTokens)
            assertEquals(10, usage.completionTokens)

            assertEquals(2, requests.size)
            val (initial, continuation) = requests.toList()
            for (request in requests) {
                val body = request.body
                assertEquals("/v1/responses", request.path)
                assertEquals("gpt-5.6-luna", body.path("model").asString())
                assertEquals("none", body.at("/reasoning/effort").asString())
                assertEquals("low", body.at("/text/verbosity").asString())
                assertEquals("chat-test", body.path("prompt_cache_key").asString())
                assertTrue(body.path("stream").asBoolean())
                assertFalse(body.has("temperature"))
                assertFalse(body.path("store").asBoolean())
                assertEquals("searchNotes", body.at("/tools/0/name").asString())
            }
            assertEquals("Reply about the user's notes.", initial.body.path("instructions").asString())
            assertEquals("developer", initial.body.at("/input/0/role").asString())
            assertEquals("The user likes music.", initial.body.at("/input/0/content").asString())
            assertEquals("What music do I like?", initial.body.at("/input/1/content").asString())
            val toolOutput = continuation.body.path("input").first { it.path("type").asString() == "function_call_output" }
            assertEquals("call_test", toolOutput.path("call_id").asString())
            assertTrue(toolOutput.path("output").asString().contains("Loves Satori."))
        }
    }

    @Test
    fun `Responses exposes truncation and the text of a completed refusal in the terminal metadata`() {
        val incomplete = response("resp_incomplete", emptyList()) + mapOf(
            "status" to "incomplete",
            "incomplete_details" to mapOf("reason" to "max_output_tokens"),
        )
        val refusal = json.readTree(
            """{"type":"message","id":"msg_test","role":"assistant","status":"completed","content":[{"type":"refusal","refusal":"I can't help with that."}]}"""
        )
        val replies = listOf(
            sse(event("response.incomplete", 0, "response" to incomplete)),
            sse(event("response.completed", 0, "response" to response("resp_refusal", listOf(refusal)))),
        )
        withResponses("text/event-stream", replies) { client, _ ->
            val terminals = replies.map {
                client.prompt().user("Question").stream().chatResponse()
                    .mapNotNull { it.result?.metadata }
                    .filter { it.finishReasonCategory != FinishReasonCategory.UNSPECIFIED }
                    .blockLast(Duration.ofSeconds(5))
            }
            val (truncated, filtered) = terminals.map { assertNotNull(it) }
            assertEquals(FinishReasonCategory.TRUNCATED, truncated.finishReasonCategory)
            assertEquals(FinishReasonCategory.FILTERED, filtered.finishReasonCategory)
            assertEquals("completed", filtered.get<String>(OpenAiResponsesMetadata.STATUS))
            assertEquals("I can't help with that.", filtered.get<String>(OpenAiResponsesMetadata.REFUSAL))
        }
    }

    @Test
    fun `the isolated search request returns only usable annotated evidence`() {
        val searchCall = json.readTree(
            """{"type":"web_search_call","id":"ws_test","status":"completed","action":{"type":"search","query":"Satori 1971 release date"}}"""
        )
        val citedMessage = json.readTree(
            """{"type":"message","id":"msg_test","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Satori was released in 1971.","annotations":[{"type":"url_citation","start_index":0,"end_index":28,"title":"Album catalog","url":"https://catalog.example/satori"},{"type":"url_citation","start_index":0,"end_index":28,"title":"Invalid","url":"file:///local/catalog"}]}]}"""
        )
        val cited = json.writeValueAsString(response("resp_cited", listOf(searchCall, citedMessage)))
        val unsourced = json.writeValueAsString(response("resp_unsourced", listOf(searchCall, outputMessage("No evidence."))))
        withResponsesContext("application/json", listOf(cited, unsourced)) { context, requests ->
            val search = webSearch(context)

            val evidence = assertNotNull(search.find("Satori 1971 release date"))
            assertEquals("Satori was released in 1971.", evidence.text)
            assertEquals(
                listOf(WebSearchSource("Album catalog", "https://catalog.example/satori", evidence.text)),
                evidence.sources,
            )
            assertEquals(Instant.EPOCH, evidence.retrievedAt)
            assertEquals(null, search.find("another release date"))

            val first = requests.first().body
            assertEquals("web_search", first.at("/tools/0/type").asString())
            assertEquals(1, first.path("tools").size())
            assertEquals(1, first.path("max_tool_calls").asInt())
            assertEquals("required", first.path("tool_choice").asString())
            assertEquals(1, first.path("input").size())
            assertEquals("Satori 1971 release date", first.at("/input/0/content").asString())
            assertEquals(2, requests.size)
        }
    }

    @Test
    fun `a transient web search error never spends the inherited Responses retries`() {
        val reply = json.writeValueAsString(response("resp_unexpected_retry", emptyList()))
        withResponsesContext("application/json", listOf(null, reply), maxRetries = 2) { context, requests ->
            assertFailsWith<RuntimeException> { webSearch(context).find("Satori release date") }
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun `each citation range stays attached to its source when evidence is rendered`() {
        val searchCall = json.readTree(
            """{"type":"web_search_call","id":"ws_test","status":"completed","action":{"type":"search","query":"Satori publication"}}"""
        )
        val title = "The original catalog calls the album Satori."
        val date = "The reissue was announced in 2019."
        val answer = "$title $date"
        val message = json.valueToTree<JsonNode>(mapOf(
            "type" to "message", "id" to "msg_test", "role" to "assistant", "status" to "completed",
            "content" to listOf(mapOf(
                "type" to "output_text", "text" to answer, "annotations" to listOf(
                    mapOf("type" to "url_citation", "title" to "Catalog", "url" to "https://example.test/title",
                        "start_index" to 0, "end_index" to title.length),
                    mapOf("type" to "url_citation", "title" to "Catalog", "url" to "https://example.test/date",
                        "start_index" to title.length + 1, "end_index" to answer.length),
                ),
            )),
        ))
        withResponsesContext("application/json", listOf(json.writeValueAsString(response("resp_citations", listOf(searchCall, message))))) {
            context, _ ->
            val evidence = assertNotNull(webSearch(context).find("Satori publication"))
            assertEquals(listOf(title, date), evidence.sources.map(WebSearchSource::excerpt))
            val blocks = WebSearchReferences().renderEvidence(evidence)
            assertTrue(blocks.contains("[1][web-source-1] — Catalog\n$title"))
            assertTrue(blocks.contains("[2][web-source-2] — Catalog\n$date"))
            assertFalse(evidence.toString().contains(title))
            assertFalse(evidence.toString().contains("https://example.test/"))
        }
    }

    @Test
    fun `citation offsets are local to each text part of a Responses result`() {
        val searchCall = json.readTree("""{"type":"web_search_call","id":"ws_test","status":"completed"}""")
        val first = "The original record came out in 1971."
        val second = "The new catalog lists Atlantic as publisher."
        val content = listOf(first, second).mapIndexed { index, text ->
            mapOf("type" to "output_text", "text" to text, "annotations" to listOf(
                mapOf("type" to "url_citation", "title" to "Catalog", "url" to "https://example.test/$index",
                    "start_index" to 0, "end_index" to text.length),
            ))
        }
        val output = json.valueToTree<JsonNode>(mapOf(
            "type" to "message", "id" to "msg_test", "role" to "assistant", "status" to "completed", "content" to content,
        ))
        val jsonBody = json.writeValueAsString(response("resp_multipart", listOf(searchCall, output)))
        withResponsesContext("application/json", listOf(jsonBody)) { context, _ ->
            val evidence = assertNotNull(webSearch(context).find("Satori publication"))
            assertEquals(listOf(first, second), evidence.sources.map(WebSearchSource::excerpt))
        }
    }

    @Test
    fun `a citation range that contains only the provider link keeps the preceding claim`() {
        val searchCall = json.readTree("""{"type":"web_search_call","id":"ws_test","status":"completed"}""")
        val claims = listOf("Альбом вышел в 1971 году.", "Первое издание выпустил лейбл «Берег».")
        val urls = listOf("https://example.test/date", "https://example.test/release", "https://example.test/label")
        val markers = urls.map { "([example.test]($it))" }
        val answer = "${claims.first()} ${markers[0]} ${markers[1]} ${claims.last()} ${markers[2]}"
        val annotations = markers.mapIndexed { index, marker ->
            val start = answer.indexOf(marker)
            mapOf("type" to "url_citation", "title" to "Catalog", "url" to urls[index],
                "start_index" to start, "end_index" to start + marker.length)
        }
        val message = json.valueToTree<JsonNode>(mapOf(
            "type" to "message", "id" to "msg_test", "role" to "assistant", "status" to "completed",
            "content" to listOf(mapOf("type" to "output_text", "text" to answer, "annotations" to annotations)),
        ))
        withResponsesContext("application/json", listOf(json.writeValueAsString(response("resp_marker", listOf(searchCall, message))))) {
            context, _ ->
            val evidence = assertNotNull(webSearch(context).use { it.find("Satori publication") })
            assertEquals(listOf(claims.first(), claims.first(), claims.last()), evidence.sources.map(WebSearchSource::excerpt))
        }
    }

    @Test
    fun `the fallback for a citation without a range excludes unrelated output text`() {
        val searchCall = json.readTree("""{"type":"web_search_call","id":"ws_test","status":"completed"}""")
        val output = json.readTree(
            """{"type":"message","id":"msg_test","role":"assistant","status":"completed","content":[
                {"type":"output_text","text":"The album was released in 1971.","annotations":[
                    {"type":"url_citation","title":"Catalog","url":"https://example.test/album","start_index":0,"end_index":0}]},
                {"type":"output_text","text":"An unsourced guess about the producer.","annotations":[]}
            ]}"""
        )
        val jsonBody = json.writeValueAsString(response("resp_no_range", listOf(searchCall, output)))
        withResponsesContext("application/json", listOf(jsonBody)) { context, _ ->
            val evidence = assertNotNull(webSearch(context).use { it.find("Satori publication") })
            assertEquals("The album was released in 1971.", evidence.text)
            assertFalse(WebSearchReferences().renderEvidence(evidence).contains("unsourced guess"))
        }
    }

    @Test
    fun `all summary draft types use strict Responses JSON Schema and decode the output text`() {
        val drafts = listOf(
            NoteDraft("Satori", "Main thought", listOf("Detail")),
            NoteBodyDraft("Main thought", listOf("Detail")),
            NoteAddendumDraft(true, null, null),
        )
        val replies = drafts.map { draft ->
            json.writeValueAsString(response("resp_draft", listOf(outputMessage(json.writeValueAsString(draft)))))
        }
        withResponses("application/json", replies) { client, requests ->
            for (draft in drafts) {
                val parsed = client.prompt().user("Summarize this discussion.")
                    .options(OpenAiResponsesChatOptions.builder().reasoningEffort("medium").verbosity("low"))
                    .call().entity(draft.javaClass) { it.useProviderStructuredOutput() }
                assertEquals(draft, parsed)
            }
            assertEquals(drafts.size, requests.size)
            for ((request, draft) in requests.zip(drafts)) {
                assertEquals("/v1/responses", request.path)
                assertEquals("medium", request.body.at("/reasoning/effort").asString())
                assertEquals("low", request.body.at("/text/verbosity").asString())
                val format = request.body.at("/text/format")
                assertEquals("json_schema", format.path("type").asString())
                assertTrue(format.path("strict").asBoolean())
                assertFalse(format.at("/schema/additionalProperties").asBoolean())
                val fields = json.valueToTree<JsonNode>(draft).propertyNames().toSet()
                assertEquals(fields, format.at("/schema/properties").propertyNames().toSet())
                assertEquals(fields, format.at("/schema/required").values().map { it.asString() }.toSet())
            }
        }
    }

    @Test
    fun `a failed provider stream propagates its error after emitted text`() {
        val failedResponse = response("resp_failed", emptyList()) + mapOf(
            "status" to "failed", "error" to mapOf("code" to "server_error", "message" to "Provider failure"),
        )
        val stream = sse(
            event("response.created", 0, "response" to response("resp_failed", emptyList())),
            event("response.output_text.delta", 1, "item_id" to "msg_test", "output_index" to 0, "content_index" to 0, "delta" to "Partial"),
            event("response.failed", 2, "response" to failedResponse),
        )

        withResponses("text/event-stream", listOf(stream)) { client, _ ->
            StepVerifier.create(client.prompt().user("Explain this.").stream().content())
                .expectNext("Partial")
                .expectError(OpenAiResponsesException::class.java)
                .verify(Duration.ofSeconds(10))
        }
    }

    @Test
    fun `the SDK retries a transient Responses error with the model's retry setting`() {
        val answer = json.writeValueAsString(response("resp_retry", listOf(outputMessage("Recovered"))))
        withResponses(
            "application/json", listOf(null, answer), maxRetries = 1, modelOverride = "alternate-text-model",
        ) { client, requests ->
            assertEquals("Recovered", client.prompt().user("Answer after a retry.").call().content())
            assertEquals(listOf("/v1/responses", "/v1/responses"), requests.map { it.path })
            assertTrue(requests.all { it.body.path("model").asString() == "alternate-text-model" })
        }
    }

    @Test
    fun `the Responses SDK times out a provider that never sends headers`() {
        val release = CountDownLatch(1)
        val answer = json.writeValueAsString(response("resp_late", emptyList()))
        withResponses("application/json", listOf(answer), timeout = Duration.ofSeconds(1), beforeReply = {
            release.await(10, TimeUnit.SECONDS)
        }) { client, requests ->
            try {
                assertFailsWith<OpenAIIoException> { client.prompt().user("Answer before the timeout.").call().content() }
                assertEquals(1, requests.size)
            } finally {
                release.countDown()
            }
        }
    }

    private fun withResponses(
        contentType: String,
        responses: List<String?>,
        maxRetries: Int = 0,
        timeout: Duration = Duration.ofSeconds(5),
        modelOverride: String? = null,
        beforeReply: () -> Unit = {},
        test: (ChatClient, LinkedBlockingQueue<Request>) -> Unit,
    ) = withResponsesContext(contentType, responses, maxRetries, timeout, modelOverride, beforeReply) { context, requests ->
        test(ChatClientConfig().chatClient(ChatClient.builder(context.getBean(ChatModel::class.java))), requests)
    }

    private fun webSearch(context: ApplicationContext) = OpenAiWebSearch(
        context.getBean(OpenAiConnectionDetails::class.java),
        context.getBean(OpenAiCommonProperties::class.java),
        context.getBean(OpenAiResponsesChatProperties::class.java),
        Clock.fixed(Instant.EPOCH, java.time.ZoneOffset.UTC),
    )

    private fun withResponsesContext(
        contentType: String,
        responses: List<String?>,
        maxRetries: Int = 0,
        timeout: Duration = Duration.ofSeconds(5),
        modelOverride: String? = null,
        beforeReply: () -> Unit = {},
        test: (ApplicationContext, LinkedBlockingQueue<Request>) -> Unit,
    ) {
        val requests = LinkedBlockingQueue<Request>()
        val remaining = ArrayDeque(responses)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val request = exchange.requestBody.use { json.readTree(it) }
                requests.add(Request(exchange.requestURI.path, request))
                beforeReply()
                val status = if (remaining.isEmpty()) 400 else 503
                val reply = remaining.removeFirstOrNull()?.toByteArray()
                if (reply == null) {
                    exchange.sendResponseHeaders(status, -1)
                } else {
                    exchange.responseHeaders.set("Content-Type", contentType)
                    exchange.sendResponseHeaders(200, reply.size.toLong())
                    exchange.responseBody.write(reply)
                }
            }
        }
        server.start()
        try {
            val runner = modelOverride?.let { contextRunner.withPropertyValues("OPENAI_CHAT_MODEL=$it") } ?: contextRunner
            runner.withPropertyValues(
                "spring.ai.openai.responses.base-url=http://127.0.0.1:${server.address.port}/v1",
                "spring.ai.openai.responses.timeout=$timeout",
                "spring.ai.openai.responses.max-retries=$maxRetries",
            ).run { context ->
                test(context, requests)
            }
        } finally {
            server.stop(0)
        }
    }

    private fun response(id: String, output: List<JsonNode>) = mapOf(
        "id" to id, "object" to "response", "model" to "gpt-5.6-luna", "created_at" to 1,
        "status" to "completed", "output" to output,
        "usage" to json.readTree(
            """{"input_tokens":12,"input_tokens_details":{"cached_tokens":4},"output_tokens":5,"output_tokens_details":{"reasoning_tokens":0},"total_tokens":17}"""
        ),
    )

    private fun outputMessage(text: String): JsonNode = json.valueToTree(
        mapOf(
            "type" to "message", "id" to "msg_test", "role" to "assistant", "status" to "completed",
            "content" to listOf(mapOf("type" to "output_text", "text" to text, "annotations" to emptyList<String>())),
        )
    )

    private fun event(type: String, sequence: Int, vararg fields: Pair<String, Any>): String =
        json.writeValueAsString(mapOf("type" to type, "sequence_number" to sequence) + fields)

    private fun sse(vararg events: String): String = events.joinToString("") { "data: $it\n\n" }

    private data class Request(val path: String, val body: JsonNode)
}
