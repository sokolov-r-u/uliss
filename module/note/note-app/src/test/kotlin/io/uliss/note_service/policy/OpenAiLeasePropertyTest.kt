package io.uliss.note_service.policy

import io.uliss.note_service.outbox.OutboxEventType
import io.uliss.note_service.outbox.OutboxProperties
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.constraints.IntRange
import org.springframework.ai.model.openai.autoconfigure.OpenAiCommonProperties
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingProperties
import org.springframework.ai.model.openai.autoconfigure.OpenAiResponsesChatProperties
import java.time.Duration
import kotlin.test.assertTrue

class OpenAiLeasePropertyTest {

    @Property
    fun `turn and summary leases cover a full search and Responses round at the SDK retry limit`(
        @ForAll @IntRange(min = 1, max = 120_000) responseTimeoutMs: Int,
        @ForAll @IntRange(min = 1, max = 120_000) embeddingTimeoutMs: Int,
        @ForAll @IntRange(min = 0, max = 6) responseRetries: Int,
        @ForAll @IntRange(min = 0, max = 6) embeddingRetries: Int,
    ) {
        val budget = OpenAiCallBudget(
            OpenAiCommonProperties(),
            OpenAiResponsesChatProperties().apply {
                timeout = Duration.ofMillis(responseTimeoutMs.toLong())
                maxRetries = responseRetries
            },
            OpenAiEmbeddingProperties().apply {
                timeout = Duration.ofMillis(embeddingTimeoutMs.toLong())
                maxRetries = embeddingRetries
            },
        )
        val outbox = OutboxLeasePolicy(budget, OutboxProperties(leaseSafetyFactor = 1.0))
        val turn = ChatTurnExecutionPolicy(budget, ChatTurnProperties(leaseSafetyFactor = 1.0))
        val sdkMaxDelayMs = 8_000L
        val minimumResponseMs = responseTimeoutMs + responseRetries * (responseTimeoutMs + sdkMaxDelayMs)
        val minimumEmbeddingMs = embeddingTimeoutMs + embeddingRetries * (embeddingTimeoutMs + sdkMaxDelayMs)
        val minimumSummaryMs = minimumEmbeddingMs + minimumResponseMs

        assertTrue(turn.lease.toMillis() >= minimumSummaryMs)
        assertTrue(outbox.leaseFor(OutboxEventType.NOTE_SUMMARY_REQUESTED).toMillis() >= minimumSummaryMs)
        assertTrue(outbox.leaseFor(OutboxEventType.NOTE_INDEX_REQUESTED).toMillis() >= minimumEmbeddingMs)
        assertTrue(outbox.leaseFor(OutboxEventType.USER_PROFILE_REFRESH_REQUESTED).toMillis() >= 2 * minimumResponseMs)
    }
}
