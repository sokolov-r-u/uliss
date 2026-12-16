package io.uliss.auth.service

import io.uliss.auth.config.TestContainersConfiguration
import io.uliss.auth.repository.UserRepository
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mail.MailSendException
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("integration")
@SpringBootTest
@Import(TestContainersConfiguration::class)
class RegistrationIntegrationTest @Autowired constructor(
    private val jdbc: JdbcTemplate,
    private val users: UserRepository,
    private val accounts: UserService,
    private val closed: RegistrationService,
    private val clock: Clock,
    private val limits: MailLimits
) {
    private val tokens = mutableListOf<String>()
    private var fail = false
    private val smtp = Mockito.mock(JavaMailSender::class.java).also {
        Mockito.doAnswer { call ->
            val message = call.getArgument<SimpleMailMessage>(0)
            if (fail) throw MailSendException("refused")
            tokens.add(requireNotNull(message.text).substringAfter('#'))
            null
        }.`when`(it).send(Mockito.any(SimpleMailMessage::class.java))
    }
    private val direct = object : ThreadPoolTaskExecutor() {
        override fun execute(task: Runnable) = task.run()
    }

    private fun open(offset: Long = 0): RegistrationService {
        val time = Clock.offset(clock, Duration.ofSeconds(offset))
        return RegistrationService(
            MailLimits(jdbc, time, 60, 5, 30), direct, jdbc, users, accounts, smtp,
            time, "https://auth.example.com", "mail@example.com", true, ""
        )
    }

    @Test
    fun `failed delivery spends cooldown but preserves link after closing`() {
        val address = "retry@example.com"
        open().request(address, "retry")
        fail = true
        open(61).request(address, "retry")
        fail = false
        open(62).request(address, "retry")
        assertTrue(closed.finish(tokens.single(), "1234567!Qq"))
    }

    @Test
    fun `an older link cannot win and concurrent submissions have one winner`() {
        open().request("race@example.com", "race")
        open(61).request("race@example.com", "race")
        assertEquals(2, tokens.size)
        assertFalse(closed.finish(tokens.first(), "1234567!Qq"))
        assertEquals(1, race { closed.finish(tokens.last(), "1234567!Qq") })
    }

    @Test
    fun `a day old link expires`() {
        open(-86401).request("expired@example.com", "expired")
        assertFalse(closed.finish(tokens.single(), "1234567!Qq"))
    }

    @Test
    fun `shared rolling quotas serialize simultaneous requests`() {
        assertEquals(1, race { limits.reserveDelivery("limit@example.com") })
        repeat(30) { assertTrue(limits.reserveRequest("192.0.2.1")) }
        assertFalse(limits.reserveRequest("192.0.2.1"))
        repeat(6) { open(it * 61L).request("hour@example.com", "hour") }
        assertEquals(5, tokens.size)
        open(3601).request("hour@example.com", "hour")
        assertEquals(6, tokens.size)
    }

    private fun race(action: () -> Boolean): Int {
        val start = CyclicBarrier(2)
        return Executors.newFixedThreadPool(2).use { pool ->
            List(2) { pool.submit<Boolean> { start.await(); action() } }.count { it.get() }
        }
    }
}
