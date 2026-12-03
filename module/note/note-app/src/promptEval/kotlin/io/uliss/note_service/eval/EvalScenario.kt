package io.uliss.note_service.eval

import io.uliss.note_service.dto.internal.ChatContextNote
import io.uliss.note_service.dto.internal.UserBackground
import io.uliss.note_service.model.ChatMessageEntity
import io.uliss.note_service.model.ChatMessageRole
import io.uliss.note_service.model.ChatMessageStatus
import io.uliss.note_service.repository.RetrievedChunk
import java.time.Instant
import java.util.UUID

enum class ScenarioKind { CHAT, DIALOGUE, SUMMARY }

data class EvalScenario(
    val id: String,
    val kind: ScenarioKind,
    val title: String,
    val turns: List<String> = emptyList(),
    val history: List<FixtureMessage> = emptyList(),
    val background: UserBackground? = null,
    val readyNote: String? = null,
    val boundaryIndex: Int? = null,
    val toolResult: String? = null,
    val expectSearch: Boolean? = null,
    val userTitle: String? = null,
    val guidance: String,
) {
    fun history(chatId: UUID): List<ChatMessageEntity> = history.map { it.message(chatId) }

    fun notes(chatId: UUID): List<ChatContextNote>? =
        readyNote?.let { listOf(ChatContextNote(chatId, title, it, main = true)) }

    fun searchResults(chatId: UUID): List<RetrievedChunk> =
        toolResult?.let { listOf(RetrievedChunk(chatId, 0, it, 1.0, title, Instant.EPOCH)) }.orEmpty()
}

data class FixtureMessage(val role: ChatMessageRole, val text: String) {
    fun message(chatId: UUID, turnId: UUID? = null) =
        ChatMessageEntity(chatId, role, text, ChatMessageStatus.COMPLETE, turnId).apply { id = UUID.randomUUID() }
}

data class EvalCorpus(val version: String, val scenarios: List<EvalScenario>) {
    init {
        require(scenarios.isNotEmpty() && scenarios.map { it.id }.distinct().size == scenarios.size)
        scenarios.forEach { scenario ->
            require(scenario.id.matches(Regex("[a-z0-9-]+")))
            when (scenario.kind) {
                ScenarioKind.CHAT -> require(scenario.turns.size == 1)
                ScenarioKind.DIALOGUE -> require(scenario.turns.size >= 2)
                ScenarioKind.SUMMARY -> require(scenario.history.isNotEmpty() && scenario.turns.isEmpty())
            }
            scenario.boundaryIndex?.let { require(it in scenario.history.indices && scenario.readyNote != null) }
        }
    }
}
