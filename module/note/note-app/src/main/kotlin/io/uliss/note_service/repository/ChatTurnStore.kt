package io.uliss.note_service.repository

import io.uliss.logging.annotation.Sensitive
import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.util.WebSearchCitationText
import io.uliss.note_service.model.projection.ChatTurn
import io.uliss.note_service.model.projection.ChatTurnStatus
import io.uliss.note_service.model.projection.RequestFingerprint
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.sql.ResultSet
import java.util.UUID

@Repository
class ChatTurnStore(
    private val jdbcTemplate: JdbcTemplate,
    private val objectMapper: ObjectMapper,
) {
    private val namedJdbcTemplate = NamedParameterJdbcTemplate(jdbcTemplate)

    /** Serializes short turn reservations for one owned chat; no provider call holds this lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lockOwnedChat(userId: UUID, chatId: UUID): Boolean =
        jdbcTemplate.query(LOCK_OWNED_CHAT_SQL, { _, _ -> true }, chatId, userId).isNotEmpty()

    fun insert(
        turnId: UUID,
        userId: UUID,
        chatId: UUID,
        idempotencyKey: UUID,
        requestFingerprint: RequestFingerprint,
        leaseMillis: Long,
        webSearchRequested: Boolean = false,
    ): ChatTurn? {
        require(leaseMillis > 0) { "leaseMillis must be positive" }
        return jdbcTemplate.query(
            INSERT_SQL,
            ::mapTurn,
            turnId,
            userId,
            chatId,
            idempotencyKey,
            requestFingerprint.toByteArray(),
            ChatTurnStatus.GENERATING.name,
            leaseMillis,
            webSearchRequested,
        ).singleOrNull()
    }

    fun findById(userId: UUID, turnId: UUID): ChatTurn? =
        jdbcTemplate.query(FIND_BY_ID_SQL, ::mapTurn, turnId, userId).singleOrNull()

    fun findByIdempotencyKey(userId: UUID, chatId: UUID, idempotencyKey: UUID): ChatTurn? =
        jdbcTemplate.query(
            FIND_BY_IDEMPOTENCY_KEY_SQL,
            ::mapTurn,
            chatId,
            userId,
            idempotencyKey,
        ).singleOrNull()

    fun findGenerating(userId: UUID, chatId: UUID): ChatTurn? =
        jdbcTemplate.query(
            FIND_GENERATING_SQL,
            ::mapTurn,
            chatId,
            userId,
            ChatTurnStatus.GENERATING.name,
        ).singleOrNull()

    fun claimExpired(
        turnId: UUID,
        userId: UUID,
        chatId: UUID,
        expectedAttempt: Int,
        maxAttempts: Int,
        leaseMillis: Long,
    ): ChatTurn? {
        require(maxAttempts > 0) { "maxAttempts must be positive" }
        require(leaseMillis > 0) { "leaseMillis must be positive" }
        return jdbcTemplate.query(
            CLAIM_EXPIRED_SQL,
            ::mapTurn,
            leaseMillis,
            turnId,
            userId,
            chatId,
            ChatTurnStatus.GENERATING.name,
            expectedAttempt,
            maxAttempts,
        ).singleOrNull()
    }

    fun transitionToTerminal(
        turnId: UUID,
        userId: UUID,
        chatId: UUID,
        attempt: Int,
        status: ChatTurnStatus,
        @Sensitive webContext: WebSearchEvidence? = null,
    ): Boolean {
        require(status != ChatTurnStatus.GENERATING) { "terminal status required" }
        return jdbcTemplate.query(
            TRANSITION_TO_TERMINAL_SQL,
            { _, _ -> true },
            status.name,
            webContext?.takeIf { status == ChatTurnStatus.COMPLETE }?.let(WebSearchCitationText::forHistory)
                ?.let(objectMapper::writeValueAsString),
            turnId,
            userId,
            chatId,
            attempt,
            ChatTurnStatus.GENERATING.name,
        ).isNotEmpty()
    }

    @Sensitive
    fun findWebContexts(userId: UUID, chatId: UUID, turnIds: Set<UUID>): Map<UUID, WebSearchEvidence> {
        if (turnIds.isEmpty()) return emptyMap()
        return namedJdbcTemplate.query(
            """SELECT id, web_context FROM note.chat_turn
                WHERE user_id = :userId AND chat_id = :chatId AND id IN (:turnIds) AND web_context IS NOT NULL""",
            mapOf("userId" to userId, "chatId" to chatId, "turnIds" to turnIds),
            { row, _ ->
                row.getObject("id", UUID::class.java) to
                    objectMapper.readValue(row.getString("web_context"), WebSearchEvidence::class.java)
            },
        ).toMap()
    }

    /** Pushes the lease of a still-generating [attempt] to at least `now + leaseMillis`; never shortens it. */
    fun extendLease(turnId: UUID, userId: UUID, chatId: UUID, attempt: Int, leaseMillis: Long): Boolean {
        require(leaseMillis > 0) { "leaseMillis must be positive" }
        return jdbcTemplate.query(
            EXTEND_LEASE_SQL,
            { _, _ -> true },
            leaseMillis,
            turnId,
            userId,
            chatId,
            attempt,
            ChatTurnStatus.GENERATING.name,
        ).isNotEmpty()
    }

    fun failExpiredAtAttemptLimit(turnId: UUID, userId: UUID, chatId: UUID, maxAttempts: Int): Boolean {
        require(maxAttempts > 0) { "maxAttempts must be positive" }
        return jdbcTemplate.query(
            FAIL_EXPIRED_AT_LIMIT_SQL,
            { _, _ -> true },
            ChatTurnStatus.FAILED.name,
            turnId,
            userId,
            chatId,
            ChatTurnStatus.GENERATING.name,
            maxAttempts,
        ).isNotEmpty()
    }

    /** Fails a generating turn whose lease expired, whatever its attempt; `false` when the lease is live again. */
    fun failExpired(turnId: UUID, userId: UUID, chatId: UUID): Boolean =
        jdbcTemplate.query(
            FAIL_EXPIRED_AT_LIMIT_SQL,
            { _, _ -> true },
            ChatTurnStatus.FAILED.name,
            turnId,
            userId,
            chatId,
            ChatTurnStatus.GENERATING.name,
            0,
        ).isNotEmpty()

    /** Moves a `FAILED` or `PARTIAL` turn back to `GENERATING` as its next attempt; null for any other status. */
    fun restartFinished(turnId: UUID, userId: UUID, chatId: UUID, leaseMillis: Long): ChatTurn? {
        require(leaseMillis > 0) { "leaseMillis must be positive" }
        return jdbcTemplate.query(
            RESTART_FINISHED_SQL,
            ::mapTurn,
            ChatTurnStatus.GENERATING.name,
            leaseMillis,
            turnId,
            userId,
            chatId,
            ChatTurnStatus.FAILED.name,
            ChatTurnStatus.PARTIAL.name,
        ).singleOrNull()
    }

    fun cancelGenerating(turnId: UUID, userId: UUID, chatId: UUID): Boolean =
        jdbcTemplate.query(
            CANCEL_GENERATING_SQL,
            { _, _ -> true },
            ChatTurnStatus.CANCELED.name,
            turnId,
            userId,
            chatId,
            ChatTurnStatus.GENERATING.name,
        ).isNotEmpty()

    private fun mapTurn(resultSet: ResultSet, @Suppress("UNUSED_PARAMETER") rowNumber: Int): ChatTurn =
        ChatTurn(
            id = resultSet.getObject("id", UUID::class.java),
            userId = resultSet.getObject("user_id", UUID::class.java),
            chatId = resultSet.getObject("chat_id", UUID::class.java),
            idempotencyKey = resultSet.getObject("idempotency_key", UUID::class.java),
            requestFingerprint = RequestFingerprint.from(resultSet.getBytes("request_fingerprint")),
            status = ChatTurnStatus.valueOf(resultSet.getString("status")),
            attempt = resultSet.getInt("attempt"),
            leaseUntil = resultSet.getTimestamp("lease_until")?.toInstant(),
            retryAfterMs = resultSet.getLong("retry_after_ms"),
            webSearchRequested = resultSet.getBoolean("web_search_requested"),
        )

    private companion object {
        const val TURN_COLUMNS = """
            id, user_id, chat_id, idempotency_key, request_fingerprint, status, attempt, lease_until, web_search_requested,
            GREATEST(
                0,
                CEIL(EXTRACT(EPOCH FROM (lease_until - CURRENT_TIMESTAMP)) * 1000)
            )::BIGINT AS retry_after_ms
        """

        const val LOCK_OWNED_CHAT_SQL = """
            SELECT id
            FROM note.chat
            WHERE id = ? AND user_id = ?
            FOR UPDATE
        """

        const val INSERT_SQL = """
            INSERT INTO note.chat_turn
                (id, user_id, chat_id, idempotency_key, request_fingerprint, status, attempt, lease_until,
                 created_at, updated_at, version, web_search_requested)
            VALUES
                (?, ?, ?, ?, ?, ?, 1,
                 CURRENT_TIMESTAMP + (? * INTERVAL '1 millisecond'),
                 CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 0, ?)
            ON CONFLICT (chat_id, idempotency_key) DO NOTHING
            RETURNING $TURN_COLUMNS
        """

        const val FIND_BY_ID_SQL = """
            SELECT $TURN_COLUMNS
            FROM note.chat_turn
            WHERE id = ? AND user_id = ?
        """

        const val FIND_BY_IDEMPOTENCY_KEY_SQL = """
            SELECT $TURN_COLUMNS
            FROM note.chat_turn
            WHERE chat_id = ? AND user_id = ? AND idempotency_key = ?
        """

        const val FIND_GENERATING_SQL = """
            SELECT $TURN_COLUMNS
            FROM note.chat_turn
            WHERE chat_id = ? AND user_id = ? AND status = ?
        """

        const val CLAIM_EXPIRED_SQL = """
            UPDATE note.chat_turn
            SET attempt = attempt + 1,
                lease_until = CURRENT_TIMESTAMP + (? * INTERVAL '1 millisecond'),
                updated_at = CURRENT_TIMESTAMP,
                version = COALESCE(version, 0) + 1
            WHERE id = ?
              AND user_id = ?
              AND chat_id = ?
              AND status = ?
              AND attempt = ?
              AND attempt < ?
              AND lease_until <= CURRENT_TIMESTAMP
            RETURNING $TURN_COLUMNS
        """

        const val TRANSITION_TO_TERMINAL_SQL = """
            UPDATE note.chat_turn
            SET status = ?, web_context = CAST(? AS jsonb), lease_until = NULL, updated_at = CURRENT_TIMESTAMP,
                version = COALESCE(version, 0) + 1
            WHERE id = ? AND user_id = ? AND chat_id = ? AND attempt = ? AND status = ?
            RETURNING id
        """

        const val EXTEND_LEASE_SQL = """
            UPDATE note.chat_turn
            SET lease_until = GREATEST(lease_until, CURRENT_TIMESTAMP + (? * INTERVAL '1 millisecond')),
                updated_at = CURRENT_TIMESTAMP,
                version = COALESCE(version, 0) + 1
            WHERE id = ? AND user_id = ? AND chat_id = ? AND attempt = ? AND status = ?
            RETURNING id
        """

        const val FAIL_EXPIRED_AT_LIMIT_SQL = """
            UPDATE note.chat_turn
            SET status = ?, lease_until = NULL, updated_at = CURRENT_TIMESTAMP,
                version = COALESCE(version, 0) + 1
            WHERE id = ?
              AND user_id = ?
              AND chat_id = ?
              AND status = ?
              AND attempt >= ?
              AND lease_until <= CURRENT_TIMESTAMP
            RETURNING id
        """

        const val RESTART_FINISHED_SQL = """
            UPDATE note.chat_turn
            SET status = ?,
                attempt = attempt + 1,
                lease_until = CURRENT_TIMESTAMP + (? * INTERVAL '1 millisecond'),
                updated_at = CURRENT_TIMESTAMP,
                version = COALESCE(version, 0) + 1
            WHERE id = ? AND user_id = ? AND chat_id = ? AND status IN (?, ?)
            RETURNING $TURN_COLUMNS
        """

        const val CANCEL_GENERATING_SQL = """
            UPDATE note.chat_turn
            SET status = ?, lease_until = NULL, updated_at = CURRENT_TIMESTAMP,
                version = COALESCE(version, 0) + 1
            WHERE id = ? AND user_id = ? AND chat_id = ? AND status = ?
            RETURNING id
        """
    }
}
