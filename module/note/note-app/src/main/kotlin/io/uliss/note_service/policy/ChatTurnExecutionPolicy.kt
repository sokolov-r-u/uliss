package io.uliss.note_service.policy

import io.uliss.note_service.service.OpenAiWebSearch
import io.uliss.note_service.util.withLeaseSafetyFactor
import org.springframework.stereotype.Component

@Component
class ChatTurnExecutionPolicy(
    budget: OpenAiCallBudget,
    properties: ChatTurnProperties,
) {
    val maxAttempts = properties.maxAttempts.also {
        require(it > 0) { "chat turn max attempts must be positive" }
    }

    // Each tool renews the lease before its own work and the next model round.
    val lease = maxOf(budget.embeddings, OpenAiWebSearch.TIMEOUT).plus(budget.responses)
        .withLeaseSafetyFactor(properties.leaseSafetyFactor)
}
