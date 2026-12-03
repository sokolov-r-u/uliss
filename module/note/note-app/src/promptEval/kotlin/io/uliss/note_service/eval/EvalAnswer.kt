package io.uliss.note_service.eval

import org.springframework.ai.chat.metadata.Usage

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
)

data class RecordedMessage(val role: String, val text: String)

data class EvalUsage(val input: Int?, val output: Int?, val cachedInput: Long?) {
    companion object {
        fun from(usage: Usage?) = usage?.takeIf { it.nativeUsage != null }?.let {
            EvalUsage(it.promptTokens, it.completionTokens, it.cacheReadInputTokens)
        }
    }
}
