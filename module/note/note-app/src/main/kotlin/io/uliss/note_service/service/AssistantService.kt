package io.uliss.note_service.service

import dev.openfeature.sdk.Client
import dev.openfeature.sdk.ImmutableContext
import io.uliss.featureflags.FeatureFlagKeys
import io.uliss.logging.logger.AppLogger
import io.uliss.note_service.dto.internal.AssistantActivity
import io.uliss.note_service.dto.internal.AssistantStreamEvent
import io.uliss.note_service.dto.internal.ChatContext
import io.uliss.note_service.dto.internal.ChatHistoryCut
import io.uliss.note_service.dto.internal.ChatTurnRequestResolution
import io.uliss.note_service.dto.internal.UserBackground
import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.model.projection.ChatTurnStatus
import io.uliss.note_service.service.output.AssistantReplyStream
import io.uliss.note_service.service.tool.NoteSearch
import io.uliss.note_service.service.tool.NotesSearchProperties
import io.uliss.note_service.service.tool.NotesSearchTool
import io.uliss.note_service.service.tool.WebSearchTool
import io.uliss.note_service.util.ChatPrompts
import io.uliss.note_service.util.WebSearchReferences
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.MessageType
import org.springframework.ai.chat.metadata.FinishReasonCategory
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import org.springframework.ai.openai.responses.OpenAiResponsesMetadata
import org.springframework.stereotype.Service
import reactor.core.Disposable
import reactor.core.Disposables
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Service
class AssistantService(
    private val chatClient: ChatClient,
    private val chatTurnService: ChatTurnService,
    private val properties: AssistantProperties,
    private val notesSearchProperties: NotesSearchProperties,
    private val webSearch: OpenAiWebSearch,
    private val featureFlags: Client,
) {
    private val log = AppLogger.of(AssistantService::class)

    /** Generations running on this instance, so canceling a turn stops its provider call instead of waiting it out. */
    private val activeGenerations = ConcurrentHashMap<UUID, Disposable>()

    /**
     * [noteSearch] backs the model's `searchNotes` tool; it is already bound to the user. [userBackground] is what
     * the model knows about the user (their profile and own description), sent ahead of the history; null when there
     * is nothing yet. [context] gives the chat's notes, which replace the history before the chat's boundary;
     * [tailBoundary] is where the chat's unsummarized tail starts (see [ChatTurnService.resolveTurnRequest]).
     */
    fun streamReply(
        userId: UUID,
        chatId: UUID,
        idempotencyKey: UUID,
        prompt: String,
        noteSearch: NoteSearch,
        userBackground: UserBackground? = null,
        context: () -> ChatContext? = { null },
        tailBoundary: () -> UUID? = { null },
        webSearchRequested: Boolean = false,
    ): AssistantReplyStream = toReplyStream(
        chatTurnService.resolveTurnRequest(userId, chatId, idempotencyKey, prompt, context, tailBoundary, webSearchRequested),
        noteSearch,
        userBackground,
    )

    /** Regenerates the failed or interrupted reply [messageId] of turn [turnId]; see [ChatTurnService.resolveRetryRequest]. */
    fun retryReply(
        userId: UUID,
        chatId: UUID,
        turnId: UUID,
        messageId: UUID,
        noteSearch: NoteSearch,
        userBackground: UserBackground? = null,
        context: () -> ChatContext? = { null },
        beforeReplace: (replyId: UUID) -> Unit,
    ): AssistantReplyStream = toReplyStream(
        chatTurnService.resolveRetryRequest(userId, chatId, turnId, messageId, context, beforeReplace),
        noteSearch,
        userBackground,
    )

    private fun toReplyStream(
        resolution: ChatTurnRequestResolution,
        noteSearch: NoteSearch,
        userBackground: UserBackground?,
    ): AssistantReplyStream {
        return when (resolution) {
            is ChatTurnRequestResolution.StartGeneration ->
                AssistantReplyStream(
                    resolution.turn.id,
                    detached(resolution.turn.id, streamNewGeneration(resolution, noteSearch, userBackground)),
                    resolution.turn.chatId,
                )

            is ChatTurnRequestResolution.AlreadyGenerating ->
                AssistantReplyStream(
                    resolution.turn.id,
                    Flux.just(AssistantStreamEvent.GenerationPending(resolution.turn.retryAfterMs)),
                    resolution.turn.chatId,
                )

            is ChatTurnRequestResolution.AlreadyFinished ->
                AssistantReplyStream(
                    resolution.turn.id,
                    Flux.just(resolution.turn.status.toReplayEvent()),
                    resolution.turn.chatId,
                )
        }
    }

    fun cancelTurn(userId: UUID, chatId: UUID, turnId: UUID) {
        // a turn that finished meanwhile keeps its generation, which is about to report the saved outcome
        if (chatTurnService.cancelTurn(userId, chatId, turnId).status == ChatTurnStatus.CANCELED) {
            activeGenerations[turnId]?.dispose()
        }
    }

    /**
     * Starts [generation] on the first subscription and runs it to its end on its own: a client that leaves (a reload,
     * a phone suspending the tab) does not cancel it, so the turn ends by the provider's outcome, not the connection's.
     * The subscriber gets the events while it listens; only [cancelTurn] stops the generation early.
     */
    private fun detached(turnId: UUID, generation: Flux<AssistantStreamEvent>): Flux<AssistantStreamEvent> = Flux.defer {
        val events = Sinks.many().unicast().onBackpressureBuffer<AssistantStreamEvent>()
        val subscription = Disposables.swap()
        activeGenerations[turnId] = subscription
        subscription.update(
            generation
                .doOnCancel {
                    events.emitNext(AssistantStreamEvent.GenerationFailed(ChatTurnStatus.CANCELED), EMIT_RETRY)
                    events.emitComplete(EMIT_RETRY)
                }
                .doFinally { activeGenerations.remove(turnId, subscription) }
                .subscribe(events::tryEmitNext, events::tryEmitError, events::tryEmitComplete)
        )
        events.asFlux()
    }

    private fun streamNewGeneration(
        resolution: ChatTurnRequestResolution.StartGeneration,
        noteSearch: NoteSearch,
        userBackground: UserBackground?,
    ): Flux<AssistantStreamEvent> = Flux.defer {
        var finishReason = FinishReasonCategory.UNSPECIFIED
        var providerStatus: String? = null
        var completedRefusal: String? = null
        var newWebContext: WebSearchEvidence? = null
        var finalizedStatus: ChatTurnStatus? = null
        Flux.usingWhen(
            Mono.fromSupplier { StringBuilder() },
            { reply ->
                // Only the tool emits here, one call at a time on its blocking thread; text never goes through it.
                val activities = Sinks.many().unicast().onBackpressureBuffer<AssistantStreamEvent>()
                val references = WebSearchReferences()
                val notesTool = NotesSearchTool(
                    chatId = resolution.turn.chatId,
                    search = noteSearch,
                    properties = notesSearchProperties,
                    // Each search adds a model call to this attempt; the lease must cover it.
                    keepLease = { chatTurnService.extendLease(resolution.turn) },
                    onSearchStarted = {
                        activities.tryEmitNext(AssistantStreamEvent.Activity(AssistantActivity.SEARCHING_NOTES))
                    },
                    onSearchFinished = {
                        activities.tryEmitNext(AssistantStreamEvent.Activity(AssistantActivity.THINKING))
                    },
                )
                val webSearchEnabled = resolution.turn.webSearchRequested || featureFlags.getBooleanValue(
                    FeatureFlagKeys.CHAT_WEB_SEARCH, false, ImmutableContext(resolution.turn.userId.toString()),
                )
                val webTool = if (webSearchEnabled) WebSearchTool(
                    chatId = resolution.turn.chatId,
                    search = webSearch::find,
                    keepLease = { chatTurnService.extendLease(resolution.turn) },
                    onSearchStarted = {
                        activities.tryEmitNext(AssistantStreamEvent.Activity(AssistantActivity.SEARCHING_WEB))
                    },
                    onSearchFinished = {
                        activities.tryEmitNext(AssistantStreamEvent.Activity(AssistantActivity.THINKING))
                    },
                    renderEvidence = { evidence ->
                        newWebContext = evidence
                        references.renderEvidence(evidence)
                    },
                ) else null
                val text = streamProviderResponses(resolution, userBackground, notesTool, webTool, references)
                    .handle<String> { response, sink ->
                        val generation = response.result ?: return@handle
                        val reason = generation.metadata.finishReasonCategory
                        if (reason != FinishReasonCategory.UNSPECIFIED) {
                            finishReason = reason
                            providerStatus = generation.metadata.get<String>(OpenAiResponsesMetadata.STATUS)
                            completedRefusal = generation.metadata.get<String>(OpenAiResponsesMetadata.REFUSAL)
                                ?.takeIf {
                                    it.isNotBlank() && reason == FinishReasonCategory.FILTERED &&
                                        providerStatus == "completed"
                                }
                        }
                        generation.output.text?.takeIf(String::isNotEmpty)?.let(sink::next)
                    }
                    .concatWith(Mono.defer {
                        Mono.justOrEmpty(completedRefusal?.takeUnless { reply.trimEnd().endsWith(it.trimEnd()) }?.let {
                            if (reply.isEmpty()) it else "\n\n$it"
                        })
                    })
                    .map(references::renderChunk)
                    .filter(String::isNotEmpty)
                    .concatWith(Mono.fromSupplier(references::finish).filter(String::isNotEmpty))
                    .onErrorResume { error ->
                        Mono.fromSupplier(references::finish).filter(String::isNotEmpty).concatWith(Mono.error(error))
                    }
                    .doOnNext(reply::append)
                    .map<AssistantStreamEvent> { AssistantStreamEvent.AppendText(it) }
                    .doFinally { activities.tryEmitComplete() }
                Flux.merge(activities.asFlux(), text)
            },
            { reply ->
                val status = when (finishReason) {
                    FinishReasonCategory.TRUNCATED, FinishReasonCategory.TOOL_CALL -> interruptedStatus(reply)
                    FinishReasonCategory.FILTERED ->
                        if (completedRefusal == null) interruptedStatus(reply) else ChatTurnStatus.COMPLETE

                    FinishReasonCategory.OTHER -> {
                        val safeStatus = providerStatus.takeIf { it == "incomplete" || it == "completed" } ?: "unknown"
                        log.warn(
                            "unknown provider finish reason for chat=${resolution.turn.chatId} turn=${resolution.turn.id} " +
                                "providerStatus=$safeStatus",
                            "streamNewGeneration",
                        )
                        if (providerStatus == "incomplete") interruptedStatus(reply) else ChatTurnStatus.COMPLETE
                    }

                    FinishReasonCategory.COMPLETED, FinishReasonCategory.UNSPECIFIED -> ChatTurnStatus.COMPLETE
                }
                persistAssistantResult(resolution, reply, status, newWebContext?.takeIf { status == ChatTurnStatus.COMPLETE })
                    .doOnNext { saved ->
                        if (saved) finalizedStatus = status
                    }
            },
            { reply, ex ->
                log.error(
                    "provider stream failed for chat=${resolution.turn.chatId} turn=${resolution.turn.id}",
                    "streamNewGeneration",
                    ex,
                )
                persistAssistantResult(resolution, reply, interruptedStatus(reply))
            },
            { reply -> persistAssistantResult(resolution, reply, interruptedStatus(reply)) },
        ).concatWith(Mono.defer {
            finalizedStatus?.let { Mono.just(it.toReplayEvent()) } ?: lostFenceEvent(resolution)
        })
    }

    /**
     * The attempt lost its fence: the turn was canceled (e.g. from another tab) or reclaimed by a newer attempt.
     * Report what the turn is now instead of failing the stream.
     */
    private fun lostFenceEvent(resolution: ChatTurnRequestResolution.StartGeneration): Mono<AssistantStreamEvent> =
        Mono.fromCallable {
            val current = chatTurnService.getTurn(resolution.turn.userId, resolution.turn.id)
            if (current.status == ChatTurnStatus.GENERATING) {
                AssistantStreamEvent.GenerationPending(current.retryAfterMs)
            } else {
                current.status.toReplayEvent()
            }
        }.subscribeOn(Schedulers.boundedElastic())

    private fun streamProviderResponses(
        resolution: ChatTurnRequestResolution.StartGeneration,
        userBackground: UserBackground?,
        notesSearchTool: NotesSearchTool,
        webSearchTool: WebSearchTool?,
        references: WebSearchReferences,
    ): Flux<ChatResponse> = Flux.defer {
        val chatId = resolution.turn.chatId
        val cut = resolution.cut
        val messages = ChatPrompts.replyMessages(userBackground, cut?.notes, resolution.history, resolution.webContext, references)
        logContext(chatId, cut, messages.count { it.messageType != MessageType.SYSTEM })
        chatClient.prompt()
            .system(if (webSearchTool == null) ChatPrompts.CHAT_SYSTEM_PROMPT else ChatPrompts.CHAT_SYSTEM_PROMPT_WITH_WEB)
            .messages(messages)
            .let { request ->
                if (webSearchTool == null) request.tools(notesSearchTool) else request.tools(notesSearchTool, webSearchTool)
            }
            .options(
                OpenAiResponsesChatOptions.builder()
                    .reasoningEffort(properties.reasoningEffort)
                    .verbosity(properties.verbosity)
                    .temperature(properties.temperature)
                    // Routes every turn of a chat to the same prompt cache; the prefix is the notes and the growing history.
                    .promptCacheKey(chatId.toString())
            )
            .stream()
            .chatResponse()
            .doOnNext { logUsage(chatId, it) }
    }

    /** What the model gets instead of the whole chat; counts only, never the text of messages or notes. */
    private fun logContext(chatId: UUID, cut: ChatHistoryCut?, sent: Int) {
        val message = if (cut == null) {
            "chat=$chatId context boundary=no notes=0 noteChars=0 overlap=0 tail=$sent skipped=0"
        } else {
            "chat=$chatId context boundary=yes notes=${cut.notes.size} noteChars=${cut.notes.sumOf { it.content.length }} " +
                    "overlap=${cut.overlap} tail=${sent - cut.overlap} skipped=${cut.skipped}"
        }
        log.info(message, "streamProviderResponses")
    }

    /** Only the final stream chunk carries usage; earlier chunks report zero prompt tokens. */
    private fun logUsage(chatId: UUID, response: ChatResponse) {
        val usage = response.metadata.usage
        if (usage.promptTokens <= 0) return
        log.info(
            "chat=$chatId usage prompt=${usage.promptTokens} cached=${usage.cacheReadInputTokens ?: 0} " +
                    "completion=${usage.completionTokens}",
            "streamProviderResponses",
        )
    }

    /** Emits whether this attempt saved the outcome; `false` means it lost its fence before finalization. */
    private fun persistAssistantResult(
        resolution: ChatTurnRequestResolution.StartGeneration,
        content: StringBuilder,
        status: ChatTurnStatus,
        webContext: WebSearchEvidence? = null,
    ): Mono<Boolean> = Mono.fromCallable {
        chatTurnService.finishGenerationAttempt(
            userId = resolution.turn.userId,
            chatId = resolution.turn.chatId,
            turnId = resolution.turn.id,
            attempt = resolution.turn.attempt,
            content = content.toString(),
            status = status,
            webContext = webContext,
        ).also { saved ->
            if (!saved) {
                log.info(
                    "chat turn id=${resolution.turn.id} attempt=${resolution.turn.attempt} lost its fence; " +
                            "$status result discarded",
                    "persistAssistantResult",
                )
            }
        }
    }
        .subscribeOn(Schedulers.boundedElastic())
        .doOnError { ex ->
            log.error(
                "failed to persist assistant reply for chat=${resolution.turn.chatId} turn=${resolution.turn.id}",
                "persistAssistantResult",
                ex,
            )
        }

    private fun interruptedStatus(content: StringBuilder): ChatTurnStatus =
        if (content.isNotEmpty()) ChatTurnStatus.PARTIAL else ChatTurnStatus.FAILED

    private fun ChatTurnStatus.toReplayEvent(): AssistantStreamEvent = when (this) {
        ChatTurnStatus.COMPLETE -> AssistantStreamEvent.GenerationCompleted
        ChatTurnStatus.PARTIAL,
        ChatTurnStatus.FAILED,
        ChatTurnStatus.CANCELED,
            -> AssistantStreamEvent.GenerationFailed(this)

        ChatTurnStatus.GENERATING -> error("a generating turn cannot be a terminal replay")
    }

    private companion object {
        /** A cancel can race the generation's last event on another thread; the sink must not drop its outcome. */
        val EMIT_RETRY: Sinks.EmitFailureHandler = Sinks.EmitFailureHandler.busyLooping(Duration.ofMillis(100))
    }
}
