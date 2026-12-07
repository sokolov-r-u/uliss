package io.uliss.note_service.eval.config

import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions

enum class EvalApi(val setting: String) {
    CHAT_COMPLETIONS("chat-completions"),
    RESPONSES("responses");

    fun options(
        model: String, effort: String, verbosity: String, cacheKey: String? = null, temperature: Double? = null,
    ): ChatOptions.Builder<*> =
        when (this) {
            CHAT_COMPLETIONS -> OpenAiChatOptions.builder().model(model)
                .reasoningEffort(effort).verbosity(verbosity).promptCacheKey(cacheKey)
                .apply { temperature?.let { temperature(it) } }
            RESPONSES -> OpenAiResponsesChatOptions.builder().model(model)
                .reasoningEffort(effort).verbosity(verbosity).promptCacheKey(cacheKey)
                .apply { temperature?.let { temperature(it) } }
        }
}
