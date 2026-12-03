package io.uliss.note_service.policy

import org.springframework.ai.model.openai.autoconfigure.OpenAiAutoConfigurationUtil
import org.springframework.ai.model.openai.autoconfigure.OpenAiCommonProperties
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingProperties
import org.springframework.ai.model.openai.autoconfigure.OpenAiResponsesChatProperties
import org.springframework.stereotype.Component
import java.time.Duration
import kotlin.math.ceil

// openai-java RetryingHttpClient caps both exponential backoff and Retry-After at eight seconds.
private const val SDK_MAX_RETRY_DELAY_SECONDS = 8L

@Component
class OpenAiCallBudget(
    commonProperties: OpenAiCommonProperties,
    responsesProperties: OpenAiResponsesChatProperties,
    embeddingProperties: OpenAiEmbeddingProperties,
) {
    val responses = budget(OpenAiAutoConfigurationUtil.resolveCommonProperties(commonProperties, responsesProperties))
    val embeddings = budget(OpenAiAutoConfigurationUtil.resolveCommonProperties(commonProperties, embeddingProperties))

    private fun budget(settings: OpenAiAutoConfigurationUtil.ResolvedConnectionProperties): Duration {
        val timeout = settings.timeout
        val maxRetries = settings.maxRetries.toLong()
        require(!timeout.isNegative && !timeout.isZero) { "OpenAI timeout must be positive" }
        require(maxRetries >= 0) { "OpenAI max retries must not be negative" }
        return timeout.multipliedBy(maxRetries + 1).plusSeconds(maxRetries * SDK_MAX_RETRY_DELAY_SECONDS)
    }
}

internal fun Duration.withLeaseSafetyFactor(factor: Double): Duration {
    require(factor >= 1.0) { "lease safety factor must be at least 1.0" }
    return Duration.ofMillis(ceil(toMillis() * factor).toLong())
}
