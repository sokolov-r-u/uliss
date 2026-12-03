package io.uliss.note_service.eval

import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration
import org.springframework.ai.model.openai.autoconfigure.OpenAiResponsesChatAutoConfiguration
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.core.io.ClassPathResource

const val NOTE_DEFAULTS_RESOURCE = "note-prompt-eval-application.yaml"

enum class EvalApi(val setting: String) {
    CHAT_COMPLETIONS("chat-completions"),
    RESPONSES("responses");

    fun options(model: String, effort: String, verbosity: String, cacheKey: String? = null): ChatOptions.Builder<*> =
        when (this) {
            CHAT_COMPLETIONS -> OpenAiChatOptions.builder().model(model)
                .reasoningEffort(effort).verbosity(verbosity).promptCacheKey(cacheKey)
            RESPONSES -> OpenAiResponsesChatOptions.builder().model(model)
                .reasoningEffort(effort).verbosity(verbosity).promptCacheKey(cacheKey)
        }
}

class EvalClients(
    api: EvalApi,
    key: String,
    model: String,
    overrides: Map<String, Any> = emptyMap(),
    useNoteDefaults: Boolean = true,
) : AutoCloseable {
    private val context = AnnotationConfigApplicationContext()

    init {
        val environment = context.environment
        if (useNoteDefaults) {
            YamlPropertySourceLoader().load("note defaults", ClassPathResource(NOTE_DEFAULTS_RESOURCE))
                .forEach { environment.propertySources.addLast(it) }
        } else {
            environment.propertySources.remove("systemProperties")
            environment.propertySources.remove("systemEnvironment")
        }
        val responses = "spring.ai.openai.responses"
        val chat = "spring.ai.openai.chat"
        val settings = mapOf(
            "spring.ai.openai.chat.api" to api.setting,
            "spring.ai.openai.api-key" to key,
            "$chat.model" to model,
            "$responses.model" to model,
        ) + if (useNoteDefaults) mapOf(
            "$chat.timeout" to environment.getRequiredProperty("$responses.timeout"),
            "$chat.max-retries" to environment.getRequiredProperty("$responses.max-retries"),
        ) else mapOf("$responses.timeout" to "60s", "$responses.max-retries" to 2)
        environment.propertySources.addFirst(MapPropertySource("promptEval", settings + overrides))
        context.register(
            ToolCallingAutoConfiguration::class.java,
            OpenAiChatAutoConfiguration::class.java,
            OpenAiResponsesChatAutoConfiguration::class.java,
        )
        context.refresh()
    }

    val client: ChatClient = ChatClient.builder(context.getBean(ChatModel::class.java)).build()
    val settings = context.environment

    override fun close() = context.close()
}
