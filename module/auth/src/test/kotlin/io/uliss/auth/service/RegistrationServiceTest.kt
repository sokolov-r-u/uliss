package io.uliss.auth.service

import io.uliss.auth.dto.RegistrationPassword
import io.uliss.auth.model.UserEntity
import io.uliss.auth.model.UserStatus
import io.uliss.auth.repository.UserRepository
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import java.time.Clock
import java.util.concurrent.RejectedExecutionException
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RegistrationServiceTest {
    private val limits = Mockito.mock(MailLimits::class.java)
    private val users = Mockito.mock(UserRepository::class.java)
    private val smtp = Mockito.mock(JavaMailSender::class.java)
    private var rejected = false
    private val executor = object : ThreadPoolTaskExecutor() {
        override fun execute(task: Runnable) {
            if (rejected) throw RejectedExecutionException()
            task.run()
        }
    }
    private val service = RegistrationService(
        limits, executor, Mockito.mock(JdbcTemplate::class.java), users, Mockito.mock(UserService::class.java),
        smtp, Clock.systemUTC(), "https://auth.example.com", "mail@example.com", false, "member@example.com"
    )

    @Test
    fun `closed registration and occupied addresses never send or reveal eligibility`() {
        Mockito.`when`(limits.reserveRequest("ip")).thenReturn(true)
        Mockito.`when`(limits.cooldown).thenReturn(60L)
        Mockito.`when`(users.findByEmail("member@example.com"))
            .thenReturn(UserEntity("member@example.com", "hash", UserStatus.DISABLED))
        assertEquals(60L, service.request("outside@example.com", "ip"))
        assertEquals(60L, service.request("member@example.com", "ip"))
        rejected = true
        assertEquals(60L, service.request("member@example.com", "ip"))
        Mockito.verify(limits, Mockito.never()).reserveDelivery(Mockito.anyString())
        Mockito.verifyNoInteractions(smtp)
    }

    @Test
    fun `password stays out of diagnostic strings`() {
        assertFalse(RegistrationPassword("sensitive-password").toString().contains("sensitive-password"))
    }
}
