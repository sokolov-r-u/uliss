package io.uliss.note_service.eval.dto

import io.uliss.note_service.dto.internal.ChatContextNote
import io.uliss.note_service.dto.internal.UserBackground
import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.model.ChatMessageEntity
import io.uliss.note_service.repository.RetrievedChunk
import java.time.Instant
import java.util.UUID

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
    val webEvidence: WebSearchEvidence? = null,
) {
    fun history(chatId: UUID): List<ChatMessageEntity> = history.map { it.message(chatId) }

    fun notes(chatId: UUID): List<ChatContextNote>? =
        readyNote?.let { listOf(ChatContextNote(chatId, title, it, main = true)) }

    fun searchResults(chatId: UUID): List<RetrievedChunk> =
        toolResult?.let { listOf(RetrievedChunk(chatId, 0, it, 1.0, title, Instant.EPOCH)) }.orEmpty()
}
