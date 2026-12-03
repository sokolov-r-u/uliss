package io.uliss.note_service.policy

import io.uliss.note_service.outbox.OutboxEventType
import io.uliss.note_service.outbox.OutboxProperties
import io.uliss.note_service.util.withLeaseSafetyFactor
import org.springframework.stereotype.Component
import java.time.Duration

/** Lease for the OpenAI SDK calls each event can make during one attempt. */
@Component
class OutboxLeasePolicy(
    budget: OpenAiCallBudget,
    outboxProperties: OutboxProperties,
) {
    private val safetyFactor = outboxProperties.leaseSafetyFactor
    private val indexLease = budget.embeddings.withLeaseSafetyFactor(safetyFactor)
    private val summaryLease = budget.embeddings.plus(budget.responses).withLeaseSafetyFactor(safetyFactor)
    private val profileLease = budget.responses.multipliedBy(2).withLeaseSafetyFactor(safetyFactor)

    fun leaseFor(type: OutboxEventType): Duration = when (type) {
        OutboxEventType.NOTE_INDEX_REQUESTED -> indexLease
        OutboxEventType.NOTE_SUMMARY_REQUESTED,
        OutboxEventType.NOTE_SUMMARY_UPDATE_REQUESTED,
        OutboxEventType.NOTE_SUMMARY_BRANCH_REQUESTED,
        OutboxEventType.NOTE_RESUMMARIZE_REQUESTED,
        -> summaryLease
        // An update of the profile and, when it grew over its limit, a compact.
        OutboxEventType.USER_PROFILE_REFRESH_REQUESTED -> profileLease
    }
}
