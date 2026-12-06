package io.uliss.note_service.service.facade

import io.uliss.exception.common.BadRequestException
import io.uliss.logging.logger.AppLogger
import io.uliss.note_service.dto.internal.ChatContext
import io.uliss.note_service.dto.internal.AssistantStreamEvent
import io.uliss.note_service.dto.internal.ChatMessageCursorPage
import io.uliss.note_service.dto.internal.ChatTailState
import io.uliss.note_service.dto.internal.SummaryChunk
import io.uliss.note_service.dto.internal.KeysetPage
import io.uliss.note_service.dto.internal.ListCursor
import io.uliss.note_service.dto.internal.ChatWithNoteCount
import io.uliss.note_service.dto.internal.UserBackground
import io.uliss.note_service.dto.response.NoteResponse
import io.uliss.note_service.exception.SummaryNoteConflictException
import io.uliss.note_service.model.ChatEntity
import io.uliss.note_service.model.NoteEntity
import io.uliss.note_service.model.SummaryMode
import io.uliss.note_service.model.projection.CurrentChatSummary
import io.uliss.note_service.service.AssistantService
import io.uliss.note_service.service.ChatService
import io.uliss.note_service.service.ChatTailProperties
import io.uliss.note_service.service.ChatTitleService
import io.uliss.note_service.service.ChatTurnService
import io.uliss.note_service.service.NoteService
import io.uliss.note_service.service.NoteSummaryService
import io.uliss.note_service.service.RagService
import io.uliss.note_service.service.UserProfileService
import io.uliss.note_service.service.output.AssistantReplyStream
import io.uliss.note_service.service.tool.NoteSearch
import io.uliss.note_service.util.NoteIconNormalizer
import io.uliss.note_service.util.TitleNormalizer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import reactor.core.publisher.Flux
import java.util.UUID

@Service
class ChatFacade(
    private val chatService: ChatService,
    private val assistantService: AssistantService,
    private val noteService: NoteService,
    private val noteSummaryService: NoteSummaryService,
    private val chatTurnService: ChatTurnService,
    private val ragService: RagService,
    private val userProfileService: UserProfileService,
    private val chatTitleService: ChatTitleService,
    private val tailProperties: ChatTailProperties,
) {
    private val log = AppLogger.of(ChatFacade::class)

    fun getChats(userId: UUID, cursor: ListCursor?, limit: Int): KeysetPage<ChatWithNoteCount> {
        val page = chatService.getChats(userId, cursor, limit)
        val counts = noteService.getNoteCounts(page.items.map { it.id })
        return page.map { ChatWithNoteCount(it, counts[it.id] ?: 0) }
    }

    fun getChat(userId: UUID, chatId: UUID): ChatWithNoteCount =
        withNoteCount(chatService.getOwnedChat(userId, chatId))

    fun getChatNotes(userId: UUID, chatId: UUID): List<NoteResponse> {
        chatService.getOwnedChat(userId, chatId)
        return noteService.getChatNotes(userId, chatId)
    }

    fun getPinnedChats(userId: UUID): List<ChatWithNoteCount> {
        val chats = chatService.getPinnedChats(userId)
        val counts = noteService.getNoteCounts(chats.map { it.id })
        return chats.map { ChatWithNoteCount(it, counts[it.id] ?: 0) }
    }

    fun pinChat(userId: UUID, chatId: UUID): ChatWithNoteCount = withNoteCount(chatService.pinChat(userId, chatId))

    fun unpinChat(userId: UUID, chatId: UUID) = chatService.unpinChat(userId, chatId)

    fun renameChat(userId: UUID, chatId: UUID, title: String): ChatWithNoteCount =
        withNoteCount(chatService.renameChat(userId, chatId, title))

    /** The chat row lock is held from the live-turn check through the delete. */
    @Transactional
    fun deleteChat(userId: UUID, chatId: UUID) {
        chatTurnService.lockChatForDeletion(userId, chatId)
        chatService.deleteChat(userId, chatId)
    }

    /** The latest page (no cursor) also carries the chat's current summary note and its unsummarized tail. */
    fun getMessages(userId: UUID, chatId: UUID, before: UUID?, limit: Int): ChatMessageCursorPage {
        val page = chatService.getMessages(userId, chatId, before, limit)
        if (before != null) return page
        val summary = noteSummaryService.findCurrentChatSummary(chatId)
        val tail = ChatTailState(
            chars = chatService.getTailChars(userId, chatId, summary?.throughMessageId),
            softChars = tailProperties.softChars,
            hardChars = tailProperties.hardChars,
            summaryInputChars = tailProperties.summaryInputChars,
            summarizing = noteSummaryService.hasPendingSummary(chatId),
        )
        return page.copy(summary = summary, tail = tail)
    }

    /**
     * A new chat (not a replayed request) is also named by the model from [prompt]: the title starts after commit,
     * in parallel with the reply, and its event joins the reply's stream, which then ends once both are done.
     */
    @Transactional
    fun streamReply(
        userId: UUID,
        chatId: UUID?,
        idempotencyKey: UUID,
        prompt: String,
        webSearchRequested: Boolean = false,
    ): AssistantReplyStream {
        val creation = if (chatId == null) chatService.createChat(userId, idempotencyKey, prompt) else null
        val chat = creation?.chat ?: chatService.getOwnedChat(userId, checkNotNull(chatId))
        val reply = assistantService.streamReply(
            userId, chat.id, idempotencyKey, prompt, noteSearch(userId, chat.id), userBackground(userId),
            chatContext(chat.id), tailBoundary(chat.id), webSearchRequested,
        )
        if (creation?.created != true) return reply
        val title = chatTitleService.generateTitle(userId, chat.id, prompt)
            .map<AssistantStreamEvent> { AssistantStreamEvent.TitleGenerated(it) }
        return reply.copy(events = Flux.merge(reply.events, title))
    }

    /** A summary note that covered the replaced reply now ends before it, in the turn's restart transaction. */
    @Transactional
    fun retryReply(userId: UUID, chatId: UUID, turnId: UUID, messageId: UUID): AssistantReplyStream {
        chatService.getOwnedChat(userId, chatId)
        return assistantService.retryReply(
            userId, chatId, turnId, messageId, noteSearch(userId, chatId), userBackground(userId), chatContext(chatId),
        ) { replyId ->
            noteSummaryService.releaseReplyForRetry(chatId, replyId)
        }
    }

    /** Read by the turn once it is reserved, inside its transaction; a retry reads it after the boundary moved. */
    private fun chatContext(chatId: UUID): () -> ChatContext? = { noteSummaryService.findChatContext(chatId) }

    /** The last message of the chat's READY main note; null (the whole chat is the tail) without one. */
    private fun tailBoundary(chatId: UUID): () -> UUID? =
        { noteSummaryService.findCurrentChatSummary(chatId)?.throughMessageId }

    private fun userBackground(userId: UUID): UserBackground? = userProfileService.findBackground(userId)

    /** The user's notes without the chat's own notes: the model already has them or the conversation they retell. */
    private fun noteSearch(userId: UUID, chatId: UUID) = NoteSearch { query, limit, minSimilarity ->
        val chatNoteIds = noteSummaryService.findChatNoteIds(chatId)
        if (chatNoteIds.isEmpty()) {
            ragService.search(userId, query, limit, minSimilarity)
        } else {
            ragService.searchExcludingNotes(userId, query, limit, minSimilarity, chatNoteIds)
        }
    }

    fun cancelTurn(userId: UUID, chatId: UUID, turnId: UUID) {
        assistantService.cancelTurn(userId, chatId, turnId)
    }

    /**
     * A known key replays its earlier result before the mode rules, so a retry after the boundary moved still gets
     * its note. CREATE needs a chat without a current note and may place the new note in [constellationId] or under
     * [parentNoteId] (not both) and take the user's [title] and [icon]; UPDATE must target the current note and have
     * new messages, and takes no place, title or icon. A new request, not a replay, lifts the chat in chat lists.
     */
    @Transactional
    fun requestSummary(
        userId: UUID,
        chatId: UUID,
        idempotencyKey: UUID,
        mode: SummaryMode,
        targetNoteId: UUID?,
        constellationId: UUID? = null,
        parentNoteId: UUID? = null,
        title: String? = null,
        icon: String? = null,
    ): NoteEntity {
        if (mode == SummaryMode.UPDATE && (constellationId != null || parentNoteId != null)) {
            throw BadRequestException("an update keeps the note's place; change it on the note")
        }
        if (mode == SummaryMode.UPDATE && title != null) {
            throw BadRequestException("an update keeps the note's title; rename the note instead")
        }
        if (mode == SummaryMode.UPDATE && icon != null) {
            throw BadRequestException("an update keeps the note's icon; change it on the note")
        }
        val userTitle = title?.takeIf { it.isNotBlank() }
            ?.let { TitleNormalizer.normalizeUserTitle(it) ?: throw BadRequestException(TitleNormalizer.USER_TITLE_RULE) }
        val userIcon = icon?.takeIf { it.isNotBlank() }
            ?.let { NoteIconNormalizer.normalize(it) ?: throw BadRequestException(NoteIconNormalizer.USER_ICON_RULE) }
        if (constellationId != null && parentNoteId != null) {
            throw BadRequestException("a new note takes one place: a constellation or a parent note")
        }
        val latestMessageId = chatService.getLatestMessageId(userId, chatId)
            ?: throw BadRequestException("chat id=$chatId has no messages to summarize")
        noteSummaryService.findSummaryReplay(userId, chatId, idempotencyKey)?.let { return it }
        val current = noteSummaryService.findCurrentChatSummary(chatId)
        val note = when (mode) {
            SummaryMode.CREATE -> {
                if (current != null) {
                    throw SummaryNoteConflictException("chat id=$chatId already has summary note id=${current.noteId}")
                }
                val chunk = firstChunk(userId, chatId, null, latestMessageId)
                noteSummaryService.requestChatSummary(
                    userId, chatId, chunk.throughMessageId, idempotencyKey, constellationId, parentNoteId, userTitle,
                    userIcon, chunk.targetMessageId,
                )
            }

            SummaryMode.UPDATE -> {
                val main = requireMainNoteWithNewMessages(chatId, current, targetNoteId, latestMessageId)
                val chunk = firstChunk(userId, chatId, main.throughMessageId, latestMessageId)
                noteSummaryService.requestChatSummaryUpdate(
                    userId, chatId, main.noteId, main.throughMessageId, chunk.throughMessageId, idempotencyKey,
                    chunk.targetMessageId,
                )
            }

            SummaryMode.BRANCH -> {
                val main = requireMainNoteWithNewMessages(chatId, current, targetNoteId, latestMessageId)
                val chunk = firstChunk(userId, chatId, main.throughMessageId, latestMessageId)
                noteSummaryService.requestChatSummaryBranch(
                    userId, chatId, main.noteId, main.throughMessageId, chunk.throughMessageId, idempotencyKey,
                    constellationId, parentNoteId, userTitle, userIcon, chunk.targetMessageId,
                )
            }
        }
        chatService.touchActivity(userId, chatId)
        return note
    }

    /**
     * The first step of a Summarize of the messages after [afterMessageId] through [latestMessageId]: all of them when
     * they fit one call, else the first chunk, with [latestMessageId] as the target the chain continues to.
     */
    private fun firstChunk(userId: UUID, chatId: UUID, afterMessageId: UUID?, latestMessageId: UUID): SummaryChunk {
        val end = chatService.findSummaryChunkEnd(
            userId, chatId, afterMessageId, latestMessageId, tailProperties.summaryInputChars,
        ) ?: latestMessageId
        if (end == latestMessageId) return SummaryChunk(end, null)
        log.info("chat=$chatId summary chunk through=$end target=$latestMessageId", "firstChunk")
        return SummaryChunk(end, latestMessageId)
    }

    /** The chat's main note when it is [targetNoteId] and the chat has messages after its boundary. */
    private fun requireMainNoteWithNewMessages(
        chatId: UUID,
        current: CurrentChatSummary?,
        targetNoteId: UUID?,
        latestMessageId: UUID,
    ): CurrentChatSummary {
        val target = targetNoteId ?: throw BadRequestException("targetNoteId is required for a chat that has a summary")
        if (current?.noteId != target) {
            throw SummaryNoteConflictException("note id=$target is not the current summary of chat id=$chatId")
        }
        if (current.throughMessageId == latestMessageId) {
            throw BadRequestException("chat id=$chatId has no new messages to summarize")
        }
        return current
    }

    private fun withNoteCount(chat: ChatEntity): ChatWithNoteCount =
        ChatWithNoteCount(chat, noteService.getNoteCounts(listOf(chat.id))[chat.id] ?: 0)
}
