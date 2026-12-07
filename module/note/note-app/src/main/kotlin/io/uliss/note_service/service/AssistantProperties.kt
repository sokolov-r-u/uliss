package io.uliss.note_service.service

import org.springframework.boot.context.properties.ConfigurationProperties

/** OpenAI per-call options for chat replies; values are passed to the provider as-is. */
@ConfigurationProperties("note.assistant")
data class AssistantProperties(
    val temperature: Double,
    val reasoningEffort: String = "none",
    val verbosity: String = "low",
) {
    init {
        require(temperature in 0.0..2.0) { "note.assistant.temperature must be between 0 and 2" }
        require(reasoningEffort == "none") { "note.assistant.temperature requires note.assistant.reasoning-effort=none" }
    }
}
