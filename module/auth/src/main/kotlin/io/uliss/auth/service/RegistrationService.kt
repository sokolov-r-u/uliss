package io.uliss.auth.service

import io.uliss.auth.dto.RegisterUserRequest
import io.uliss.auth.repository.UserRepository
import io.uliss.logging.annotation.Sensitive
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.slf4j.LoggerFactory
import java.util.concurrent.RejectedExecutionException
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.util.HexFormat

@Service
class RegistrationService(
    private val limits: MailLimits,
    @Qualifier("deliveryExecutor") private val executor: ThreadPoolTaskExecutor,
    private val jdbc: JdbcTemplate,
    private val users: UserRepository,
    private val userService: UserService,
    private val mail: JavaMailSender,
    private val clock: Clock,
    @Value("\${app.auth.issuer}") private val issuer: String,
    @Value("\${registration.from:no-reply@uliss.home}") private val from: String,
    @Value("\${registration.open:false}") private val openRegistration: Boolean,
    @Value("\${registration.invited:}") invited: String
) {
    private val invitations = invited.split(',').map { it.trim().lowercase() }.toSet()
    private val random = SecureRandom()

    private val log = LoggerFactory.getLogger(javaClass)

    fun request(address: String, ip: String): Long {
        if (limits.reserveRequest(ip)) {
            try {
                executor.execute {
                    try {
                        deliver(address)
                    } catch (failure: Exception) {
                        log.warn("Registration delivery failed: {}", failure.javaClass.simpleName)
                    }
                }
            } catch (_: RejectedExecutionException) {
                log.warn("Registration queue full")
            }
        }
        return limits.cooldown
    }

    private fun deliver(address: String) {
        val email = address.lowercase()
        if (!openRegistration && email !in invitations || users.findByEmail(email) != null) return
        if (!limits.reserveDelivery(email)) return
        val issued = clock.instant()
        val token = HexFormat.of().formatHex(ByteArray(32).also(random::nextBytes))
        mail.send(SimpleMailMessage().apply {
            setFrom(from)
            setTo(email)
            subject = "Complete your Uliss registration"
            text = "Choose your password within 24 hours:\n\n${issuer.trimEnd('/')}/register/finish#$token"
        })
        jdbc.update(
            """insert into auth.registration_link(email, digest, issued_at, expires_at) values (?, ?, ?, ?)
               on conflict (email) do update set digest = excluded.digest, issued_at = excluded.issued_at,
               expires_at = excluded.expires_at where registration_link.issued_at < excluded.issued_at""",
            email, digest(token), Timestamp.from(issued), Timestamp.from(clock.instant().plus(Duration.ofDays(1)))
        )
    }

    @Transactional
    fun finish(@Sensitive token: String, @Sensitive password: String): Boolean {
        val email = jdbc.queryForList(
            "delete from auth.registration_link where digest = ? and expires_at > ? returning email",
            String::class.java, digest(token), Timestamp.from(clock.instant())
        ).singleOrNull() ?: return false
        if (users.findByEmail(email) != null) return false
        userService.register(RegisterUserRequest(email, password))
        return true
    }

    private fun digest(token: String) =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray()))
}
