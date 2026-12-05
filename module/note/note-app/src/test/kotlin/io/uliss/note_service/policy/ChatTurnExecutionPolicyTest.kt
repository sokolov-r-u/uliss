package io.uliss.note_service.policy

import org.junit.jupiter.api.Test
import org.springframework.ai.model.openai.autoconfigure.OpenAiCommonProperties
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingProperties
import org.springframework.ai.model.openai.autoconfigure.OpenAiResponsesChatProperties
import org.springframework.ai.retry.autoconfigure.SpringAiRetryProperties
import org.springframework.boot.http.client.HttpClientSettings
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration
import kotlin.test.assertEquals

class ChatTurnExecutionPolicyTest {

    @Test
    fun `a turn lease covers web search when it takes longer than the embedding budget`() {
        val common = OpenAiCommonProperties().apply {
            timeout = Duration.ofSeconds(2)
            maxRetries = 0
        }
        val budget = OpenAiCallBudget(common, OpenAiResponsesChatProperties(), OpenAiEmbeddingProperties())
        val policy = ChatTurnExecutionPolicy(budget, ChatTurnProperties(leaseSafetyFactor = 1.0))

        assertEquals(Duration.ofSeconds(17), policy.lease)
    }

    @Test
    fun `a turn lease covers the Responses round and the embedding before a tool continuation`() {
        ApplicationContextRunner()
            .withUserConfiguration(ChatTurnExecutionPolicy::class.java, OpenAiCallBudget::class.java)
            .withBean(ChatTurnProperties::class.java, { ChatTurnProperties(leaseSafetyFactor = 1.3) })
            .withBean(OpenAiCommonProperties::class.java, {
                OpenAiCommonProperties().apply {
                    timeout = Duration.ofSeconds(15)
                    maxRetries = 1
                }
            })
            .withBean(OpenAiResponsesChatProperties::class.java, {
                OpenAiResponsesChatProperties().apply {
                    timeout = Duration.ofSeconds(40)
                    maxRetries = 2
                }
            })
            .withBean(OpenAiEmbeddingProperties::class.java, { OpenAiEmbeddingProperties() })
            .withBean(SpringAiRetryProperties::class.java, { SpringAiRetryProperties().apply { maxAttempts = 2 } })
            .withBean(HttpClientSettings::class.java, {
                HttpClientSettings.defaults().withConnectTimeout(Duration.ofSeconds(10)).withReadTimeout(Duration.ofSeconds(120))
            })
            .run { context ->
                val policy = context.getBean(ChatTurnExecutionPolicy::class.java)
                // Responses 136s and embeddings 38s, including up to 8s of Retry-After per retry.
                assertEquals(Duration.ofMillis(226_200), policy.lease)
            }
    }
}
