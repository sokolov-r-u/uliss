package io.uliss.note_service.eval.dto

data class EvalAnswer(
    val prompt: List<RecordedMessage>,
    val text: String,
    val toolQueries: List<String> = emptyList(),
    val toolResults: List<String> = emptyList(),
    val elapsedMs: Long,
    val firstTextMs: Long? = null,
    val usage: EvalUsage? = null,
    val schemaValid: Boolean? = null,
    val schema: String? = null,
    val rawOutput: String? = null,
    val webQueries: List<String> = emptyList(),
    val webResults: List<String> = emptyList(),
)
