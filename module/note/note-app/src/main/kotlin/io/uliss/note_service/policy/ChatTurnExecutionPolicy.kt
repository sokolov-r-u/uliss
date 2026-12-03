package io.uliss.note_service.policy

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

    // The same lease is used at reservation and renewed by searchNotes for one embedding and the next model round.
    val lease = budget.embeddings.plus(budget.responses).withLeaseSafetyFactor(properties.leaseSafetyFactor)
}
