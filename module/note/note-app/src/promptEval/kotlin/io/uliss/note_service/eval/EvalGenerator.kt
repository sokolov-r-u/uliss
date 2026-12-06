package io.uliss.note_service.eval

import io.uliss.note_service.dto.internal.ChatSummaryContext
import io.uliss.note_service.dto.internal.NoteBodyDraft
import io.uliss.note_service.dto.internal.NoteDraft
import io.uliss.note_service.dto.internal.NotePlaceDescription
import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.eval.config.EvalApi
import io.uliss.note_service.eval.dto.EvalAnswer
import io.uliss.note_service.eval.dto.EvalScenario
import io.uliss.note_service.eval.dto.EvalUsage
import io.uliss.note_service.eval.dto.EvalVariant
import io.uliss.note_service.eval.dto.FixtureMessage
import io.uliss.note_service.eval.dto.RecordedMessage
import io.uliss.note_service.eval.dto.ScenarioKind
import io.uliss.note_service.model.ChatMessageRole
import io.uliss.note_service.service.tool.NotesSearchProperties
import io.uliss.note_service.service.tool.NotesSearchTool
import io.uliss.note_service.service.tool.WebSearchTool
import io.uliss.note_service.util.ChatHistoryWindow
import io.uliss.note_service.util.ChatPrompts
import io.uliss.note_service.util.TitleNormalizer
import io.uliss.note_service.util.WebSearchReferences
import java.time.Duration
import java.util.UUID
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.model.ToolContext
import org.springframework.ai.converter.BeanOutputConverter
import org.springframework.ai.converter.StructuredOutputConverter
import org.springframework.ai.support.ToolCallbacks
import org.springframework.ai.tool.ToolCallback
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class EvalGenerator(
    private val clients: EvalClients,
    private val variant: EvalVariant,
    private val json: JsonMapper,
    private val fixtureWebSearch: Boolean = false,
) {
    fun generate(scenario: EvalScenario, record: (EvalAnswer) -> Unit) {
        val chatId = UUID.randomUUID()
        val history = scenario.history(chatId).toMutableList()
        if (scenario.kind == ScenarioKind.SUMMARY) {
            record(summary(scenario, chatId))
            return
        }
        val boundaryId = scenario.boundaryIndex?.let { history[it].id }
        val webContext = mutableMapOf<UUID, WebSearchEvidence>()
        for (question in scenario.turns) {
            val turnId = UUID.randomUUID()
            history += FixtureMessage(ChatMessageRole.USER, question).message(chatId, turnId)
            val cut = boundaryId?.let {
                ChatHistoryWindow.selectAfterBoundary(
                    history, it, turnId,
                    integer("note.assistant.context.overlap-messages"),
                    integer("note.assistant.context.overlap-max-chars"),
                )
            }
            val references = WebSearchReferences()
            val messages = ChatPrompts.replyMessages(
                scenario.background, cut?.let { scenario.notes(chatId) }, cut?.messages ?: history, webContext, references,
            )
            val answer = chat(scenario, chatId, messages, references, { webContext[turnId] = it }, record)
            check(answer.text.isNotBlank()) { "Empty chat answer" }
            history += FixtureMessage(ChatMessageRole.ASSISTANT, answer.text).message(chatId, turnId)
        }
    }

    private fun chat(
        scenario: EvalScenario,
        chatId: UUID,
        messages: List<Message>,
        references: WebSearchReferences,
        storeEvidence: (WebSearchEvidence) -> Unit,
        record: (EvalAnswer) -> Unit,
    ): EvalAnswer {
        val queries = mutableListOf<String>()
        val toolResults = mutableListOf<String>()
        val webQueries = mutableListOf<String>()
        val webResults = mutableListOf<String>()
        val tool = NotesSearchTool(
            chatId, { _, _, _ -> scenario.searchResults(chatId) },
            NotesSearchProperties(
                integer("note.assistant.notes-search.top-k"),
                clients.settings.getRequiredProperty("note.assistant.notes-search.min-similarity").toDouble(),
                integer("note.assistant.notes-search.max-calls-per-turn"),
            ),
            { true }, {}, {},
        )
        val callbacks = mutableListOf(recordCalls(tool, queries, toolResults))
        if (fixtureWebSearch) {
            val webTool = WebSearchTool(
                chatId, { scenario.webEvidence }, { true }, {}, {},
                { evidence ->
                    storeEvidence(evidence)
                    references.renderEvidence(evidence)
                },
            )
            callbacks += recordCalls(webTool, webQueries, webResults)
        }
        val start = System.nanoTime()
        var firstTextMs: Long? = null
        var usage: EvalUsage? = null
        val text = StringBuilder()
        val system = if (fixtureWebSearch) ChatPrompts.CHAT_SYSTEM_PROMPT_WITH_WEB else ChatPrompts.CHAT_SYSTEM_PROMPT
        val prompt = listOf(RecordedMessage("SYSTEM", system)) +
            messages.map { RecordedMessage(it.messageType.name, it.text.orEmpty()) }
        fun snapshot() = EvalAnswer(
            prompt, references.renderChunk(text.toString()) + references.finish(), queries.toList(), toolResults.toList(),
            elapsed(start), firstTextMs, usage,
            webQueries = webQueries.toList(), webResults = webResults.toList(),
        )
        clients.client.prompt()
            .system(system)
            .messages(messages)
            .tools(*callbacks.toTypedArray())
            .options(variant.api.options(
                variant.model, variant.chatEffort, variant.chatVerbosity, chatId.toString(),
                temperature = variant.settings["chat-temperature"]?.toDouble(),
            ))
            .stream().chatResponse()
            .doOnNext { response ->
                EvalUsage.from(response.metadata.usage)?.let { usage = it }
                response.result?.output?.text?.takeIf(String::isNotEmpty)?.let {
                    if (firstTextMs == null) firstTextMs = elapsed(start)
                    text.append(it)
                }
            }
            .doOnError { record(snapshot()) }
            .blockLast(Duration.ofMinutes(12))
        return snapshot().also(record)
    }

    private fun recordCalls(tool: Any, queries: MutableList<String>, results: MutableList<String>): ToolCallback {
        val delegate = ToolCallbacks.from(tool).single()
        return object : ToolCallback by delegate {
            override fun call(toolInput: String): String = call(toolInput, null)

            override fun call(toolInput: String, toolContext: ToolContext?): String {
                queries += json.readTree(toolInput).path("query").asString()
                return delegate.call(toolInput, toolContext).also(results::add)
            }
        }
    }

    private fun summary(scenario: EvalScenario, chatId: UUID): EvalAnswer {
        val prompt = ChatPrompts.noteSummaryUserPrompt(
            ChatSummaryContext(scenario.title, scenario.history(chatId)),
            NotePlaceDescription(emptyList(), emptyList()),
            scenario.searchResults(chatId), scenario.userTitle, userBackground = scenario.background,
        )
        val start = System.nanoTime()
        val call = clients.client.prompt().system(ChatPrompts.NOTE_SUMMARY_SYSTEM_PROMPT).user(prompt)
            .options(variant.api.options(variant.model, variant.summaryEffort, variant.summaryVerbosity)).call()
        val messages = listOf(RecordedMessage("SYSTEM", ChatPrompts.NOTE_SUMMARY_SYSTEM_PROMPT), RecordedMessage("USER", prompt))
        return if (scenario.userTitle == null) {
            draft(call, NoteDraft::class.java, messages, start) { note ->
                val body = note.toNoteContent()
                renderNote(TitleNormalizer.normalizeNoteTitle(note.title, body), body)
            }
        } else {
            draft(call, NoteBodyDraft::class.java, messages, start) { note ->
                renderNote(scenario.userTitle, note.toNoteContent())
            }
        }
    }

    private fun <T : Any> draft(
        call: ChatClient.CallResponseSpec,
        type: Class<T>,
        prompt: List<RecordedMessage>,
        start: Long,
        render: (T) -> String,
    ): EvalAnswer {
        val converter = BeanOutputConverter(type)
        val capturingConverter = object : StructuredOutputConverter<Result<T>> {
            override fun getFormat() = converter.format
            override fun getJsonSchema() = converter.jsonSchema
            override fun convert(source: String) = runCatching { converter.convert(source) }
        }
        val result = call.responseEntity(capturingConverter) { it.useProviderStructuredOutput() }
        val raw = result.response()?.result?.output?.text.orEmpty()
        val rendered = result.entity()?.mapCatching(render)?.getOrNull()
        val schema = json.readTree(converter.jsonSchema)
        val valid = runCatching { matchesSchema(json.readTree(raw), schema) }.getOrDefault(false)
        return EvalAnswer(
            prompt, rendered ?: raw, elapsedMs = elapsed(start), usage = EvalUsage.from(result.response()?.metadata?.usage),
            schemaValid = valid && rendered != null, schema = converter.jsonSchema, rawOutput = raw,
        )
    }

    // The two note draft schemas use objects with required fields, strings and arrays of strings.
    private fun matchesSchema(value: JsonNode, schema: JsonNode): Boolean {
        val alternatives = schema.path("anyOf")
        if (alternatives.isArray) return alternatives.any { matchesSchema(value, it) }
        val type = schema.path("type")
        val matchesType = when {
            type.isArray -> type.any { it.asString().equals(value.nodeType.name, ignoreCase = true) }
            else -> type.asString().equals(value.nodeType.name, ignoreCase = true)
        }
        if (!matchesType) return false
        return when {
            value.isObject -> {
                val properties = schema.path("properties")
                schema.path("required").all { value.has(it.asString()) } && value.properties().all { (name, child) ->
                    properties.has(name) && matchesSchema(child, properties.path(name))
                }
            }
            value.isArray -> value.all { matchesSchema(it, schema.path("items")) }
            else -> true
        }
    }

    private fun renderNote(title: String?, body: String): String = listOfNotNull(title, body).joinToString("\n\n")
    private fun elapsed(start: Long): Long = Duration.ofNanos(System.nanoTime() - start).toMillis()
    private fun integer(property: String) = clients.settings.getRequiredProperty(property).toInt()
}
