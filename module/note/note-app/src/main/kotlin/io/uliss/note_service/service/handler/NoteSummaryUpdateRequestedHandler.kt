package io.uliss.note_service.service.handler

import io.uliss.exception.common.NotFoundException
import io.uliss.logging.logger.AppLogger
import io.uliss.note_service.dto.internal.NoteAddendumDraft
import io.uliss.note_service.exception.NonRetryableOutboxException
import io.uliss.note_service.model.OutboxEventEntity
import io.uliss.note_service.model.payload.NoteSummaryUpdateRequestedPayload
import io.uliss.note_service.outbox.OutboxEventType
import io.uliss.note_service.outbox.OutboxHandler
import io.uliss.note_service.service.ChatService
import io.uliss.note_service.service.ChatTailProperties
import io.uliss.note_service.service.NoteHierarchyService
import io.uliss.note_service.service.NoteSummaryService
import io.uliss.note_service.service.RagService
import io.uliss.note_service.service.UserProfileService
import io.uliss.note_service.util.ChatPrompts
import io.uliss.note_service.util.SummaryChainStep
import io.uliss.note_service.util.SummaryRetrievalQuery
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.LocalDate

@Component
class NoteSummaryUpdateRequestedHandler(
    private val objectMapper: ObjectMapper,
    private val chatClient: ChatClient,
    private val chatService: ChatService,
    private val ragService: RagService,
    private val noteSummaryService: NoteSummaryService,
    private val noteHierarchyService: NoteHierarchyService,
    private val userProfileService: UserProfileService,
    private val properties: NoteSummaryProperties,
    private val tailProperties: ChatTailProperties,
    /** Addendum dates are UTC; tests pass a fixed clock. */
    private val clock: Clock = Clock.systemUTC(),
) : OutboxHandler {

    private val log = AppLogger.of(NoteSummaryUpdateRequestedHandler::class)

    override val type: OutboxEventType = OutboxEventType.NOTE_SUMMARY_UPDATE_REQUESTED

    override fun handle(event: OutboxEventEntity) {
        val payload = objectMapper.readValue(event.payload, NoteSummaryUpdateRequestedPayload::class.java)
        val context = try {
            chatService.getSummaryUpdateContext(
                payload.userId, payload.chatId, payload.afterMessageId, payload.throughMessageId,
            )
        } catch (_: NotFoundException) {
            throw NonRetryableOutboxException("chat id=${payload.chatId} was deleted before the update of note id=${payload.noteId}")
        }
        val note = noteSummaryService.findReadyNote(payload.userId, payload.noteId)
            ?: throw NonRetryableOutboxException("note id=${payload.noteId} is gone or not ready for its summary update")
        // read now, not at request time: the user may have moved the note while the event waited
        val place = noteHierarchyService.getPlaceDescription(payload.userId, payload.noteId)
        val relatedChunks = ragService.searchExcluding(
            userId = payload.userId,
            query = SummaryRetrievalQuery.build(context, properties.retrievalQueryMaxChars),
            limit = properties.retrievalTopK,
            minSimilarity = properties.retrievalMinSimilarity,
            excludeNoteId = payload.noteId,
        )
        val draft: NoteAddendumDraft? = chatClient.prompt()
            .system(ChatPrompts.NOTE_UPDATE_SYSTEM_PROMPT)
            .user(
                ChatPrompts.noteUpdateUserPrompt(
                    note.title, note.content.orEmpty(), context, place, relatedChunks, note.icon,
                    userProfileService.findBackground(payload.userId),
                )
            )
            .options(
                OpenAiResponsesChatOptions.builder()
                    .reasoningEffort(properties.reasoningEffort)
                    .verbosity(properties.verbosity)
            )
            .call()
            .entity(NoteAddendumDraft::class.java) { it.useProviderStructuredOutput() }
        val addendum = checkNotNull(draft) { "summary update model returned no draft" }.toAddendumContent()
        // read before applying, so the next step is queued in the same transaction
        val next = SummaryChainStep.next(
            chatService, payload.userId, payload.chatId, payload.throughMessageId, payload.targetMessageId,
            tailProperties.summaryInputChars,
        )
        noteSummaryService.applyChatSummaryUpdate(
            payload.userId,
            payload.idempotencyKey,
            payload.noteId,
            payload.chatId,
            payload.afterMessageId,
            payload.throughMessageId,
            addendum,
            LocalDate.now(clock),
            next,
        )
    }
}
