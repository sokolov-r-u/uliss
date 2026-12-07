package io.uliss.note_service.eval

import com.sun.net.httpserver.HttpServer
import io.uliss.note_service.eval.config.EvalApi
import io.uliss.note_service.eval.dto.EvalAnswer
import io.uliss.note_service.eval.dto.EvalCorpus
import io.uliss.note_service.eval.dto.EvalGrade
import io.uliss.note_service.eval.dto.EvalScenario
import io.uliss.note_service.eval.dto.EvalVariant
import io.uliss.note_service.eval.dto.FixtureMessage
import io.uliss.note_service.eval.dto.RecordedMessage
import io.uliss.note_service.eval.dto.ScenarioKind
import io.uliss.note_service.model.ChatMessageRole
import io.uliss.note_service.util.ChatPrompts
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

class PromptEvalWireTest {
    private val json = JsonMapper.builder().build()

    @Test
    fun `both APIs send the same summary prompt and native note schema`() {
        val scenario = EvalScenario(
            "summary", ScenarioKind.SUMMARY, "A discussion",
            history = listOf(FixtureMessage(ChatMessageRole.USER, "I start writing from an example.")),
            guidance = "Capture the method.",
        )
        val requests = EvalApi.entries.map { api ->
            val output = """{"title":"Writing from an example","mainThought":"Start with an example.","secondaryThoughts":[]}"""
            withWire(api, listOf("application/json" to summaryResponse(api, output))) { client, calls ->
                val answers = mutableListOf<EvalAnswer>()
                EvalGenerator(client, variant(api), json).generate(scenario, answers::add)
                assertEquals(true, answers.single().schemaValid)
                assertTrue(answers.single().text.contains("Start with an example."))
                val request = calls.single()
                assertEquals(if (api == EvalApi.RESPONSES) "/v1/responses" else "/v1/chat/completions", request.first)
                val body = request.second
                assertEquals("gpt-5.6-luna", body.path("model").asString())
                val events = body.path(if (api == EvalApi.RESPONSES) "input" else "messages")
                assertTrue(events.toString().contains("I start writing from an example."))
                val schema = if (api == EvalApi.RESPONSES) body.at("/text/format/schema") else body.at("/response_format/json_schema/schema")
                assertTrue(schema.path("properties").has("mainThought"))
                assertTrue(schema.path("properties").has("title"))
                val effort = if (api == EvalApi.RESPONSES) body.at("/reasoning/effort") else body.path("reasoning_effort")
                assertEquals("medium", effort.asString())
                if (api == EvalApi.RESPONSES) assertFalse(body.has("temperature"))
                schema
            }
        }
        assertEquals(requests[0], requests[1])
    }

    @Test
    fun `chat completions uses stateless streaming with the notes tool and records the actual query`() {
        val scenario = EvalScenario(
            "search", ScenarioKind.CHAT, "Books",
            turns = listOf("What did I write about books?"),
            toolResult = "Liked the pauses in the novel.",
            guidance = "Use the note.",
        )
        val call = mapOf("index" to 0, "id" to "call_test", "type" to "function", "function" to mapOf(
            "name" to "searchNotes", "arguments" to """{"query":"books"}""",
        ))
        val first = completionStream(
            completionChunk(mapOf("role" to "assistant", "tool_calls" to listOf(call))),
            completionChunk(emptyMap(), "tool_calls"),
        )
        val second = completionStream(
            completionChunk(mapOf("role" to "assistant", "content" to "You liked the pauses.")),
            completionChunk(emptyMap(), "stop"),
        )
        withWire(EvalApi.CHAT_COMPLETIONS, listOf("text/event-stream" to first, "text/event-stream" to second)) { client, calls ->
            val answers = mutableListOf<EvalAnswer>()
            EvalGenerator(client, variant(EvalApi.CHAT_COMPLETIONS).copy(settings = mapOf("chat-temperature" to "0.7")), json)
                .generate(scenario, answers::add)
            assertEquals("You liked the pauses.", answers.single().text)
            assertEquals(listOf("books"), answers.single().toolQueries)
            assertTrue(answers.single().toolResults.single().contains("Liked the pauses"))
            val body = calls.first().second
            assertEquals("none", body.path("reasoning_effort").asString())
            assertEquals(0.7, body.path("temperature").asDouble())
            assertEquals("low", body.path("verbosity").asString())
            assertEquals(true, body.path("stream").asBoolean())
            assertTrue(body.path("messages").toString().contains(ChatPrompts.CHAT_SYSTEM_PROMPT.take(60)))
            assertTrue(body.at("/tools/0/function/parameters/properties").has("query"))
            assertTrue(calls.last().second.path("messages").toString().contains("Liked the pauses"))
        }
    }

    @Test
    fun `standard Responses evaluation sends only notes search and the regular chat prompt`() {
        val api = EvalApi.RESPONSES
        val scenario = EvalScenario("standard", ScenarioKind.CHAT, "A fact", listOf("What is 2 + 2?"), guidance = "Four.")
        withWire(api, listOf("text/event-stream" to responsesTextStream("answer", "Four."))) { client, calls ->
            val answers = mutableListOf<EvalAnswer>()
            EvalGenerator(client, variant(api).copy(settings = mapOf("chat-temperature" to "0.7")), json)
                .generate(scenario, answers::add)

            val body = calls.single().second
            assertEquals(0.7, body.path("temperature").asDouble())
            assertEquals(listOf("searchNotes"), body.path("tools").toList().map { it.path("name").asString() })
            assertEquals(ChatPrompts.CHAT_SYSTEM_PROMPT, answers.single().prompt.first { it.role == "SYSTEM" }.text)
        }
    }

    @Test
    fun `Responses chat omits unset temperature even with a model default`() {
        val api = EvalApi.RESPONSES
        val scenario = EvalScenario("control", ScenarioKind.CHAT, "A fact", listOf("What is 2 + 2?"), guidance = "Four.")
        withWire(api, listOf("text/event-stream" to responsesTextStream("answer", "Four.")),
            overrides = mapOf("spring.ai.openai.responses.temperature" to 0.3),
            useConfiguredTemperature = false,
        ) { client, calls ->
            EvalGenerator(client, variant(api), json).generate(scenario) {}
            assertFalse(calls.single().second.has("temperature"))
        }
    }

    @Test
    fun `the web corpus records one fixed search and reuses the evidence on a follow up`() {
        val corpusJson = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
        val corpus = requireNotNull(javaClass.getResourceAsStream("/web-search-scenarios.json")).use {
            corpusJson.readValue(it, EvalCorpus::class.java)
        }
        val scenario = corpus.scenarios.first { it.id == "unknown-album-follow-up" }
        val source = requireNotNull(scenario.webEvidence).sources.single()
        val toolCall = json.readTree(
            """{"type":"function_call","id":"fc_test","call_id":"call_test","name":"searchWeb","arguments":"{\"query\":\"Маяк над водой дата релиза\"}","status":"completed"}"""
        )
        val firstAnswer = "Альбом вышел 13 мая 2004 года [1][web-source-1]."
        val secondAnswer = "На лейбле «Берег»."
        val api = EvalApi.RESPONSES
        val replies = listOf(
            responsesStream("search", toolCall),
            responsesTextStream("first", firstAnswer),
            responsesTextStream("second", secondAnswer),
        ).map { "text/event-stream" to it }

        withWire(api, replies) { client, calls ->
            val answers = mutableListOf<EvalAnswer>()
            EvalGenerator(client, variant(api), json, fixtureWebSearch = true).generate(scenario, answers::add)

            assertEquals(2, answers.size)
            val tools = calls.first().second.path("tools").toList().map { it.path("name").asString() }
            assertEquals(listOf("searchNotes", "searchWeb"), tools)
            assertEquals(listOf("Маяк над водой дата релиза"), answers.flatMap(EvalAnswer::webQueries))
            assertTrue(answers.first().webResults.single().contains("13 мая 2004 года"))
            assertTrue(answers.first().text.contains("[1](<${source.url}>)"))
            assertEquals(secondAnswer, answers.last().text)
            assertTrue(requireNotNull(source.url) !in calls.last().second.path("input").toString())
            assertTrue("[web-source-1]" !in calls.last().second.path("input").toString())
            assertTrue(calls.last().second.path("input").toString().contains("вышел 13 мая 2004 года на лейбле"))
            val evidenceItem = calls.last().second.path("input").single { it.toString().contains("Public web evidence") }
            assertEquals("assistant", evidenceItem.path("role").asString())
            assertTrue("<web_evidence>" in evidenceItem.toString())
            assertTrue(calls.elementAt(1).second.path("input").any {
                it.path("type").asString() == "function_call_output" && "<web_evidence>" in it.path("output").asString()
            })
            assertEquals(3, calls.size)
        }
    }

    @Test
    fun `web evaluation exposes search even when the fixture has no evidence`() {
        val api = EvalApi.RESPONSES
        val scenario = EvalScenario("empty-web", ScenarioKind.CHAT, "A fact", listOf("Check the release date."), guidance = "Unconfirmed.")
        val toolCall = json.readTree(
            """{"type":"function_call","id":"fc_test","call_id":"call_test","name":"searchWeb","arguments":"{\"query\":\"release date\"}","status":"completed"}""",
        )
        val replies = listOf(
            "text/event-stream" to responsesStream("search", toolCall),
            "text/event-stream" to responsesTextStream("answer", "Unconfirmed."),
        )
        withWire(api, replies) { client, calls ->
            val answers = mutableListOf<EvalAnswer>()
            EvalGenerator(client, variant(api), json, fixtureWebSearch = true).generate(scenario, answers::add)

            assertEquals(listOf("release date"), answers.single().webQueries)
            assertTrue(calls.last().second.path("input").any {
                it.path("type").asString() == "function_call_output" &&
                    "Web search could not confirm the requested fact." in it.path("output").asString()
            })
        }
    }

    @Test
    fun `a named note uses the body schema and retains malformed or extra fields for inspection`() {
        val scenario = EvalScenario(
            "named", ScenarioKind.SUMMARY, "A discussion",
            history = listOf(FixtureMessage(ChatMessageRole.USER, "Try short essays.")),
            userTitle = "Reading habits", guidance = "Preserve the suggestion.",
        )
        val valid = """{"mainThought":"Read short essays.","secondaryThoughts":[]}"""
        val invalid = listOf("{not-json}", """{"mainThought":"Read short essays.","unexpected":true}""")
        for (payload in listOf(valid) + invalid) {
            val api = EvalApi.RESPONSES
            withWire(api, listOf("application/json" to summaryResponse(api, payload))) { client, calls ->
                val answers = mutableListOf<EvalAnswer>()
                EvalGenerator(client, variant(api), json).generate(scenario, answers::add)
                assertEquals(payload, answers.single().rawOutput)
                assertEquals(payload == valid, answers.single().schemaValid)
                assertEquals(false, calls.single().second.at("/text/format/schema/properties").has("title"))
            }
        }
    }

    @Test
    fun `judge sends a blind rubric with its own model settings`() {
        val scenario = EvalScenario("short", ScenarioKind.CHAT, "A short calculation", listOf("What is 2 + 2?"), guidance = "Four.")
        val payload = json.writeValueAsString(mapOf("grades" to EvalJudge.criteria(scenario.kind).keys.map {
            EvalGrade(it, 2, "The answer says four.")
        }))
        val api = EvalApi.RESPONSES
        withWire(api, listOf("application/json" to summaryResponse(api, payload)), useNoteDefaults = false) { client, calls ->
            val output = EvalAnswer(listOf(RecordedMessage("USER", "What is 2 + 2?")), "Four.", elapsedMs = 1)
            val grades = EvalJudge(client, "judge-snapshot", json).assess(scenario, listOf(output))
            assertEquals(5, grades.size)
            val body = calls.single().second
            assertEquals("judge-snapshot", body.path("model").asString())
            assertEquals("medium", body.at("/reasoning/effort").asString())
            assertEquals("low", body.at("/text/verbosity").asString())
            assertEquals(false, body.has("temperature"))
            assertTrue(body.path("input").toString().contains("What is 2 + 2?"))
            assertEquals(false, body.path("input").toString().contains("gpt-5.6-luna"))
        }
    }

    private fun variant(api: EvalApi) =
        EvalVariant(api.setting, api, "gpt-5.6-luna", "none", "low", "medium", "low", "sha", "prompt")

    private fun <T> withWire(
        api: EvalApi,
        replies: List<Pair<String, String>>,
        useNoteDefaults: Boolean = true,
        overrides: Map<String, Any> = emptyMap(),
        useConfiguredTemperature: Boolean = true,
        exercise: (EvalClients, LinkedBlockingQueue<Pair<String, JsonNode>>) -> T,
    ): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = LinkedBlockingQueue<Pair<String, JsonNode>>()
        val pending = ArrayDeque(replies)
        server.createContext("/") { exchange ->
            exchange.use {
                val body = exchange.requestBody.use { json.readTree(it) }
                requests += exchange.requestURI.path to body
                val response = pending.removeFirstOrNull()
                if (response == null) {
                    exchange.sendResponseHeaders(400, -1)
                } else {
                    val bytes = response.second.toByteArray()
                    exchange.responseHeaders.set("Content-Type", response.first)
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
        }
        server.start()
        try {
            val prefix = if (api == EvalApi.RESPONSES) "responses" else "chat"
            return EvalClients(api, "test-key", "gpt-5.6-luna", mapOf(
                "spring.ai.openai.$prefix.base-url" to "http://127.0.0.1:${server.address.port}/v1",
                "spring.ai.openai.$prefix.max-retries" to 0,
            ) + overrides, useNoteDefaults, useConfiguredTemperature).use { exercise(it, requests) }
        } finally {
            server.stop(0)
        }
    }

    private fun summaryResponse(api: EvalApi, output: String): String {
        val body = when (api) {
            EvalApi.CHAT_COMPLETIONS -> mapOf(
                "id" to "chat_test", "object" to "chat.completion", "created" to 1, "model" to "gpt-5.6-luna",
                "choices" to listOf(mapOf("index" to 0, "finish_reason" to "stop", "message" to mapOf("role" to "assistant", "content" to output))),
                "usage" to mapOf("prompt_tokens" to 24, "completion_tokens" to 10, "total_tokens" to 34),
            )
            EvalApi.RESPONSES -> mapOf(
                "id" to "resp_test", "object" to "response", "created_at" to 1, "model" to "gpt-5.6-luna", "status" to "completed",
                "output" to listOf(mapOf("id" to "msg_test", "type" to "message", "role" to "assistant", "status" to "completed",
                    "content" to listOf(mapOf("type" to "output_text", "text" to output, "annotations" to emptyList<String>())))),
                "usage" to json.readTree("""{"input_tokens":24,"input_tokens_details":{"cached_tokens":4},"output_tokens":10,"output_tokens_details":{"reasoning_tokens":0},"total_tokens":34}"""),
            )
        }
        return json.writeValueAsString(body)
    }

    private fun completionChunk(delta: Map<String, Any>, finish: String? = null) = json.writeValueAsString(
        mapOf("id" to "chat_test", "object" to "chat.completion.chunk", "created" to 1, "model" to "gpt-5.6-luna",
            "choices" to listOf(mapOf("index" to 0, "delta" to delta, "finish_reason" to finish))),
    )

    private fun completionStream(vararg events: String) = events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private fun responsesTextStream(id: String, text: String): String {
        val output = json.readTree(summaryResponse(EvalApi.RESPONSES, text)).at("/output/0")
        return responsesStream(id, output, text)
    }

    private fun responsesStream(id: String, output: JsonNode, text: String? = null): String {
        fun response(items: List<JsonNode>) = mapOf(
            "id" to "resp_$id", "object" to "response", "model" to "gpt-5.6-luna",
            "created_at" to 1, "status" to "completed", "output" to items,
        )
        val events = buildList {
            add(mapOf("type" to "response.created", "response" to response(emptyList())))
            text?.let {
                add(mapOf("type" to "response.output_text.delta", "item_id" to "msg_test",
                    "output_index" to 0, "content_index" to 0, "delta" to it))
            }
            add(mapOf("type" to "response.output_item.done", "output_index" to 0, "item" to output))
            add(mapOf("type" to "response.completed", "response" to response(listOf(output))))
        }
        return events.mapIndexed { index, event ->
            "data: ${json.writeValueAsString(event + ("sequence_number" to index))}\n\n"
        }.joinToString("")
    }
}
