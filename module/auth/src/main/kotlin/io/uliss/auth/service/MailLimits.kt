package io.uliss.auth.service

import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Clock

@Service
class MailLimits(
    private val jdbc: JdbcTemplate,
    private val clock: Clock,
    @Value("\${registration.cooldown:60}") val cooldown: Long,
    @Value("\${registration.per-address:5}") private val perAddress: Int,
    @Value("\${registration.per-ip:30}") private val perIp: Int
) {
    @Transactional
    fun reserveRequest(ip: String) = reserve("ip:$ip", perIp, 0)

    @Transactional
    fun reserveDelivery(email: String) = reserve("email:${email.lowercase()}", perAddress, cooldown)

    private fun reserve(bucket: String, limit: Int, delay: Long): Boolean {
        jdbc.queryForList("select pg_advisory_xact_lock(hashtextextended(?, 0))", bucket)
        val now = clock.instant()
        val recent = jdbc.queryForList(
            "select attempted_at from auth.mail_attempt where bucket = ? and attempted_at > ?",
            Timestamp::class.java, bucket, Timestamp.from(now.minusSeconds(maxOf(3600, delay)))
        )
        if (recent.size >= limit || recent.any { requireNotNull(it).toInstant().isAfter(now.minusSeconds(delay)) }) return false
        jdbc.update("insert into auth.mail_attempt values (?, ?)", bucket, Timestamp.from(now))
        return true
    }

    @Scheduled(fixedDelay = 3600000)
    fun cleanup() {
        val now = clock.instant()
        jdbc.update("delete from auth.mail_attempt where attempted_at <= ?", Timestamp.from(now.minusSeconds(maxOf(3600, cooldown))))
        jdbc.update("delete from auth.registration_link where expires_at <= ?", Timestamp.from(now))
    }
}
