package io.uliss.note_service

import io.uliss.note_service.dto.internal.ChatTurnRequestResolution
import io.uliss.note_service.exception.ChatTurnAlreadyGeneratingException
import io.uliss.note_service.exception.IdempotencyKeyReusedException
import io.uliss.note_service.model.ChatEntity
import io.uliss.note_service.model.projection.ChatTurnStatus
import io.uliss.note_service.policy.ChatTurnExecutionPolicy
import io.uliss.note_service.repository.ChatRepository
import io.uliss.note_service.service.ChatTurnService
import io.uliss.note_service.service.facade.ChatFacade
import io.uliss.note_service.service.output.AssistantReplyStream
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChatTurnIdempotencyIntegrationTest : NoteIntegrationTest() {

    @Autowired
    lateinit var chatTurnService: ChatTurnService

    @Autowired
    lateinit var chatFacade: ChatFacade

    @Autowired
    lateinit var chatRepository: ChatRepository

    @Autowired
    lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    lateinit var transactionTemplate: TransactionTemplate

    @Autowired
    lateinit var executionPolicy: ChatTurnExecutionPolicy

    @Test
    fun `initial turn atomically creates a titled chat and is replay-safe`() {
        val userId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val content = "  Explain PostgreSQL locks\nwithout jargon  "

        val first = chatFacade.streamReply(userId, null, idempotencyKey, content)
        val replay = chatFacade.streamReply(userId, null, idempotencyKey, content)
        val firstChatId = assertNotNull(first.chatId)

        assertEquals(firstChatId, replay.chatId)
        assertEquals(first.turnId, replay.turnId)
        assertEquals(
            "Explain PostgreSQL locks",
            chatRepository.findById(firstChatId).orElseThrow().title,
        )
        assertTurnRows(firstChatId, first.turnId, expectedUserMessages = 1, expectedAssistantMessages = 0)
    }

    @Test
    fun `web search choice is saved with the turn and bound to its request key`() {
        val userId = UUID.randomUUID()
        val key = UUID.randomUUID()
        val first = chatFacade.streamReply(userId, null, key, "Find today's news", webSearchRequested = true)
        val chatId = assertNotNull(first.chatId)

        assertTrue(chatTurnService.getTurn(userId, first.turnId).webSearchRequested)
        val replay = chatFacade.streamReply(userId, chatId, key, "Find today's news", webSearchRequested = true)
        assertEquals(first.turnId, replay.turnId)
        assertFailsWith<IdempotencyKeyReusedException> {
            chatFacade.streamReply(userId, chatId, key, "Find today's news")
        }
    }

    @Test
    fun `initial retry with changed content is rejected without changing the original chat`() {
        val userId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val first = chatFacade.streamReply(userId, null, idempotencyKey, "Original question")
        val chatId = assertNotNull(first.chatId)

        assertFailsWith<IdempotencyKeyReusedException> {
            chatFacade.streamReply(userId, null, idempotencyKey, "Changed question")
        }

        assertEquals("Original question", chatRepository.findById(chatId).orElseThrow().title)
        assertTurnRows(chatId, first.turnId, expectedUserMessages = 1, expectedAssistantMessages = 0)
    }

    @Test
    fun `initial creation rollback removes the chat turn and user message together`() {
        val userId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        var rolledBackChatId: UUID? = null

        assertFailsWith<ExpectedRollback> {
            transactionTemplate.executeWithoutResult {
                rolledBackChatId = chatFacade.streamReply(userId, null, idempotencyKey, "retry me").chatId
                throw ExpectedRollback()
            }
        }
        val deletedChatId = checkNotNull(rolledBackChatId)

        assertEquals(null, chatRepository.findByUserIdAndIdempotencyKey(userId, idempotencyKey))
        assertEquals(0, count("SELECT COUNT(*) FROM note.chat_turn WHERE user_id = ?", userId))
        assertEquals(0, count("SELECT COUNT(*) FROM note.chat_message WHERE chat_id = ?", deletedChatId))

        val retry = chatFacade.streamReply(userId, null, idempotencyKey, "retry me")
        val retryChatId = assertNotNull(retry.chatId)
        assertNotEquals(deletedChatId, retryChatId)
        assertTurnRows(retryChatId, retry.turnId, expectedUserMessages = 1, expectedAssistantMessages = 0)
    }

    @Test
    fun `chat creation key stays on the chat and first turn only`() {
        val userId = UUID.randomUUID()
        val creationKey = UUID.randomUUID()
        val initial = chatFacade.streamReply(userId, null, creationKey, "First question")
        val chatId = assertNotNull(initial.chatId)
        assertTrue(
            chatTurnService.finishGenerationAttempt(
                userId,
                chatId,
                initial.turnId,
                1,
                "First answer",
                ChatTurnStatus.COMPLETE,
            )
        )

        val nextTurnKey = UUID.randomUUID()
        val next = chatFacade.streamReply(userId, chatId, nextTurnKey, "Follow-up question")

        assertEquals(chatId, next.chatId)
        assertNotEquals(initial.turnId, next.turnId)
        assertEquals(
            creationKey,
            jdbcTemplate.queryForObject(
                "SELECT idempotency_key FROM note.chat WHERE id = ?",
                UUID::class.java,
                chatId,
            ),
        )
        assertEquals(
            setOf(creationKey, nextTurnKey),
            jdbcTemplate.queryForList(
                "SELECT idempotency_key FROM note.chat_turn WHERE chat_id = ?",
                UUID::class.java,
                chatId,
            ).toSet(),
        )
    }

    @Test
    fun `the same creation key is isolated between users`() {
        val firstUserId = UUID.randomUUID()
        val secondUserId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()

        val first = chatFacade.streamReply(firstUserId, null, idempotencyKey, "hello")
        val second = chatFacade.streamReply(secondUserId, null, idempotencyKey, "hello")

        assertNotEquals(first.chatId, second.chatId)
        assertNotEquals(first.turnId, second.turnId)
        assertEquals(first.chatId, chatRepository.findByUserIdAndIdempotencyKey(firstUserId, idempotencyKey)?.id)
        assertEquals(second.chatId, chatRepository.findByUserIdAndIdempotencyKey(secondUserId, idempotencyKey)?.id)
    }

    @Test
    fun `initial title truncates by Unicode code points and includes the ellipsis`() {
        val content = "  ${"😀".repeat(48)}   tail  "

        val reply = chatFacade.streamReply(
            UUID.randomUUID(),
            null,
            UUID.randomUUID(),
            content,
        )

        val title = chatRepository.findById(assertNotNull(reply.chatId)).orElseThrow().title
        assertEquals("${"😀".repeat(47)}...", title)
        assertEquals(50, title.codePointCount(0, title.length))
    }

    @Test
    fun `concurrent initial replay recovers the same backend-generated chat`() {
        val userId = UUID.randomUUID()
        val idempotencyKey = UUID.randomUUID()
        val winnerReady = CountDownLatch(1)
        val releaseWinner = CountDownLatch(1)
        val replayStarted = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val winner = executor.submit<AssistantReplyStream> {
                transactionTemplate.execute {
                    val reply = chatFacade.streamReply(userId, null, idempotencyKey, "hello")
                    winnerReady.countDown()
                    check(releaseWinner.await(5, TimeUnit.SECONDS)) { "winner release timed out" }
                    reply
                }
            }
            assertTrue(winnerReady.await(5, TimeUnit.SECONDS), "winner did not reach the commit barrier")

            val replay = executor.submit<AssistantReplyStream> {
                replayStarted.countDown()
                chatFacade.streamReply(userId, null, idempotencyKey, "hello")
            }
            assertTrue(replayStarted.await(5, TimeUnit.SECONDS), "replay did not start")
            assertFailsWith<TimeoutException> { replay.get(250, TimeUnit.MILLISECONDS) }

            releaseWinner.countDown()
            val first = winner.get(5, TimeUnit.SECONDS)
            val duplicate = replay.get(5, TimeUnit.SECONDS)
            val firstChatId = assertNotNull(first.chatId)

            assertEquals(firstChatId, duplicate.chatId)
            assertEquals(first.turnId, duplicate.turnId)
            assertTurnRows(firstChatId, first.turnId, expectedUserMessages = 1, expectedAssistantMessages = 0)
        } finally {
            releaseWinner.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `concurrent replay waits for the reservation and returns the same turn`() {
        val userId = UUID.randomUUID()
        val chatId = createChat(userId)
        val idempotencyKey = UUID.randomUUID()
        val winnerReady = CountDownLatch(1)
        val releaseWinner = CountDownLatch(1)
        val replayStarted = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val winner = executor.submit<ChatTurnRequestResolution> {
                transactionTemplate.execute {
                    val resolution = chatTurnService.resolveTurnRequest(userId, chatId, idempotencyKey, "hello")
                    winnerReady.countDown()
                    check(releaseWinner.await(5, TimeUnit.SECONDS)) { "winner release timed out" }
                    resolution
                }
            }
            assertTrue(winnerReady.await(5, TimeUnit.SECONDS), "winner did not reach the commit barrier")

            val replay = executor.submit<ChatTurnRequestResolution> {
                replayStarted.countDown()
                chatTurnService.resolveTurnRequest(userId, chatId, idempotencyKey, "hello")
            }
            assertTrue(replayStarted.await(5, TimeUnit.SECONDS), "replay did not start")
            assertFailsWith<TimeoutException> { replay.get(250, TimeUnit.MILLISECONDS) }

            releaseWinner.countDown()
            val first = assertIs<ChatTurnRequestResolution.StartGeneration>(winner.get(5, TimeUnit.SECONDS))
            val duplicate = assertIs<ChatTurnRequestResolution.AlreadyGenerating>(
                replay.get(5, TimeUnit.SECONDS)
            )

            assertEquals(first.turn.id, duplicate.turn.id)
            assertTurnRows(chatId, first.turn.id, expectedUserMessages = 1, expectedAssistantMessages = 0)
        } finally {
            releaseWinner.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `concurrent different key is rejected after the active reservation commits`() {
        val userId = UUID.randomUUID()
        val chatId = createChat(userId)
        val firstKey = UUID.randomUUID()
        val secondKey = UUID.randomUUID()
        val winnerReady = CountDownLatch(1)
        val releaseWinner = CountDownLatch(1)
        val contenderStarted = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val winner = executor.submit<ChatTurnRequestResolution> {
                transactionTemplate.execute {
                    val resolution = chatTurnService.resolveTurnRequest(userId, chatId, firstKey, "first")
                    winnerReady.countDown()
                    check(releaseWinner.await(5, TimeUnit.SECONDS)) { "winner release timed out" }
                    resolution
                }
            }
            assertTrue(winnerReady.await(5, TimeUnit.SECONDS), "winner did not reach the commit barrier")

            val contender = executor.submit<Boolean> {
                contenderStarted.countDown()
                try {
                    chatTurnService.resolveTurnRequest(userId, chatId, secondKey, "second")
                    false
                } catch (_: ChatTurnAlreadyGeneratingException) {
                    true
                }
            }
            assertTrue(contenderStarted.await(5, TimeUnit.SECONDS), "contender did not start")
            assertFailsWith<TimeoutException> { contender.get(250, TimeUnit.MILLISECONDS) }

            releaseWinner.countDown()
            val first = assertIs<ChatTurnRequestResolution.StartGeneration>(winner.get(5, TimeUnit.SECONDS))
            assertTrue(contender.get(5, TimeUnit.SECONDS))
            assertEquals(1, count("SELECT COUNT(*) FROM note.chat_turn WHERE chat_id = ?", chatId))
            assertTurnRows(chatId, first.turn.id, expectedUserMessages = 1, expectedAssistantMessages = 0)
        } finally {
            releaseWinner.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `rollback releases the reservation and user message for retry`() {
        val userId = UUID.randomUUID()
        val chatId = createChat(userId)
        val idempotencyKey = UUID.randomUUID()

        assertFailsWith<ExpectedRollback> {
            transactionTemplate.executeWithoutResult {
                chatTurnService.resolveTurnRequest(userId, chatId, idempotencyKey, "retry me")
                throw ExpectedRollback()
            }
        }
        assertEquals(0, count("SELECT COUNT(*) FROM note.chat_turn WHERE chat_id = ?", chatId))
        assertEquals(0, count("SELECT COUNT(*) FROM note.chat_message WHERE chat_id = ?", chatId))

        val retry = assertIs<ChatTurnRequestResolution.StartGeneration>(
            chatTurnService.resolveTurnRequest(userId, chatId, idempotencyKey, "retry me")
        )

        assertTurnRows(chatId, retry.turn.id, expectedUserMessages = 1, expectedAssistantMessages = 0)
    }

    @Test
    fun `expired reclaim fences the old attempt and persists one assistant message`() {
        val userId = UUID.randomUUID()
        val chatId = createChat(userId)
        val idempotencyKey = UUID.randomUUID()
        val first = assertIs<ChatTurnRequestResolution.StartGeneration>(
            chatTurnService.resolveTurnRequest(userId, chatId, idempotencyKey, "recover", webSearchRequested = true)
        )
        jdbcTemplate.update(
            "UPDATE note.chat_turn SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = ?",
            first.turn.id,
        )

        val reclaimed = assertIs<ChatTurnRequestResolution.StartGeneration>(
            chatTurnService.resolveTurnRequest(userId, chatId, idempotencyKey, "recover", webSearchRequested = true)
        )

        assertEquals(2, reclaimed.turn.attempt)
        assertTrue(reclaimed.turn.webSearchRequested)
        assertEquals(
            false,
            chatTurnService.finishGenerationAttempt(
                userId,
                chatId,
                first.turn.id,
                first.turn.attempt,
                "stale",
                ChatTurnStatus.COMPLETE,
            ),
        )
        assertTrue(
            chatTurnService.finishGenerationAttempt(
                userId,
                chatId,
                reclaimed.turn.id,
                reclaimed.turn.attempt,
                "current",
                ChatTurnStatus.COMPLETE,
            )
        )
        assertEquals("current", singleAssistantContent(reclaimed.turn.id))
        assertTurnRows(chatId, reclaimed.turn.id, expectedUserMessages = 1, expectedAssistantMessages = 1)
    }

    @Test
    fun `concurrent finalization commits one assistant message`() {
        val userId = UUID.randomUUID()
        val chatId = createChat(userId)
        val resolution = assertIs<ChatTurnRequestResolution.StartGeneration>(
            chatTurnService.resolveTurnRequest(userId, chatId, UUID.randomUUID(), "finish once")
        )
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val outcomes = listOf("first", "second").map { content ->
                executor.submit<Boolean> {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS)) { "finalization start timed out" }
                    chatTurnService.finishGenerationAttempt(
                        userId,
                        chatId,
                        resolution.turn.id,
                        resolution.turn.attempt,
                        content,
                        ChatTurnStatus.COMPLETE,
                    )
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS), "finalizers did not reach the start barrier")
            start.countDown()

            assertEquals(1, outcomes.count { it.get(5, TimeUnit.SECONDS) })
            assertTurnRows(chatId, resolution.turn.id, expectedUserMessages = 1, expectedAssistantMessages = 1)
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `cancellation is durable idempotent and fences the provider attempt`() {
        val userId = UUID.randomUUID()
        val chatId = createChat(userId)
        val resolution = assertIs<ChatTurnRequestResolution.StartGeneration>(
            chatTurnService.resolveTurnRequest(userId, chatId, UUID.randomUUID(), "cancel me")
        )

        val canceled = chatTurnService.cancelTurn(userId, chatId, resolution.turn.id)
        val replay = chatTurnService.cancelTurn(userId, chatId, resolution.turn.id)

        assertEquals(ChatTurnStatus.CANCELED, canceled.status)
        assertEquals(ChatTurnStatus.CANCELED, replay.status)
        assertEquals(
            false,
            chatTurnService.finishGenerationAttempt(
                userId,
                chatId,
                resolution.turn.id,
                resolution.turn.attempt,
                "late",
                ChatTurnStatus.COMPLETE,
            ),
        )
        assertEquals("CANCELED", singleAssistantStatus(resolution.turn.id))
        assertTurnRows(chatId, resolution.turn.id, expectedUserMessages = 1, expectedAssistantMessages = 1)
    }

    @Test
    fun `expired turn at the attempt limit becomes failed once`() {
        val userId = UUID.randomUUID()
        val chatId = createChat(userId)
        val idempotencyKey = UUID.randomUUID()
        val resolution = assertIs<ChatTurnRequestResolution.StartGeneration>(
            chatTurnService.resolveTurnRequest(userId, chatId, idempotencyKey, "exhaust retries")
        )
        jdbcTemplate.update(
            """
                UPDATE note.chat_turn
                SET attempt = ?, lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second'
                WHERE id = ?
            """.trimIndent(),
            executionPolicy.maxAttempts,
            resolution.turn.id,
        )

        val failed = assertIs<ChatTurnRequestResolution.AlreadyFinished>(
            chatTurnService.resolveTurnRequest(userId, chatId, idempotencyKey, "exhaust retries")
        )
        val replay = assertIs<ChatTurnRequestResolution.AlreadyFinished>(
            chatTurnService.resolveTurnRequest(userId, chatId, idempotencyKey, "exhaust retries")
        )

        assertEquals(ChatTurnStatus.FAILED, failed.turn.status)
        assertEquals(ChatTurnStatus.FAILED, replay.turn.status)
        assertEquals("FAILED", singleAssistantStatus(resolution.turn.id))
        assertTurnRows(chatId, resolution.turn.id, expectedUserMessages = 1, expectedAssistantMessages = 1)
    }

    @Test
    fun `a new message is not blocked by another turn whose lease expired`() {
        // e.g. the service restarted mid-stream and the client lost the turn's key
        val userId = UUID.randomUUID()
        val chatId = createChat(userId)
        val abandoned = assertIs<ChatTurnRequestResolution.StartGeneration>(
            chatTurnService.resolveTurnRequest(userId, chatId, UUID.randomUUID(), "lost in a restart")
        )
        jdbcTemplate.update(
            "UPDATE note.chat_turn SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = ?",
            abandoned.turn.id,
        )

        val next = assertIs<ChatTurnRequestResolution.StartGeneration>(
            chatTurnService.resolveTurnRequest(userId, chatId, UUID.randomUUID(), "next question")
        )

        assertNotEquals(abandoned.turn.id, next.turn.id)
        assertEquals(ChatTurnStatus.FAILED, chatTurnService.getTurn(userId, abandoned.turn.id).status)
        assertEquals("FAILED", singleAssistantStatus(abandoned.turn.id))
        assertEquals(false, chatTurnService.finishGenerationAttempt(
            userId, chatId, abandoned.turn.id, abandoned.turn.attempt, "late", ChatTurnStatus.COMPLETE,
        ))
    }

    @Test
    fun `a turn with a live lease still blocks another message`() {
        val userId = UUID.randomUUID()
        val chatId = createChat(userId)
        chatTurnService.resolveTurnRequest(userId, chatId, UUID.randomUUID(), "still thinking")

        assertFailsWith<ChatTurnAlreadyGeneratingException> {
            chatTurnService.resolveTurnRequest(userId, chatId, UUID.randomUUID(), "impatient")
        }
    }

    private fun createChat(userId: UUID): UUID =
        chatRepository.save(ChatEntity(userId, "Chat turn idempotency test")).id

    private fun assertTurnRows(
        chatId: UUID,
        turnId: UUID,
        expectedUserMessages: Int,
        expectedAssistantMessages: Int,
    ) {
        assertEquals(1, count("SELECT COUNT(*) FROM note.chat_turn WHERE id = ? AND chat_id = ?", turnId, chatId))
        assertEquals(
            expectedUserMessages,
            count(
                "SELECT COUNT(*) FROM note.chat_message WHERE turn_id = ? AND role = 'USER'",
                turnId,
            ),
        )
        assertEquals(
            expectedAssistantMessages,
            count(
                "SELECT COUNT(*) FROM note.chat_message WHERE turn_id = ? AND role = 'ASSISTANT'",
                turnId,
            ),
        )
    }

    private fun singleAssistantContent(turnId: UUID): String =
        jdbcTemplate.queryForObject(
            "SELECT content FROM note.chat_message WHERE turn_id = ? AND role = 'ASSISTANT'",
            String::class.java,
            turnId,
        ) ?: error("assistant message not found")

    private fun singleAssistantStatus(turnId: UUID): String =
        jdbcTemplate.queryForObject(
            "SELECT status FROM note.chat_message WHERE turn_id = ? AND role = 'ASSISTANT'",
            String::class.java,
            turnId,
        ) ?: error("assistant message not found")

    private fun count(sql: String, vararg arguments: Any): Int =
        jdbcTemplate.queryForObject(sql, Int::class.java, *arguments) ?: 0

    private class ExpectedRollback : RuntimeException()
}
