package io.uliss.auth.controller

import io.uliss.auth.config.TestContainersConfiguration
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import kotlin.test.assertFalse
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

@ExtendWith(OutputCaptureExtension::class)
@Testcontainers
@Tag("integration")
@SpringBootTest(properties = ["registration.invited=reader@example.com"])
@AutoConfigureMockMvc
@Import(TestContainersConfiguration::class)
class RegistrationMailTest {
    @Autowired
    lateinit var mvc: MockMvc

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("deliveryExecutor")
    lateinit var delivery: org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor

    @Test
    fun `a delivered link survives previews and creates only one account across browsers`(output: CapturedOutput) {
        mvc.post("/register") {
            param("email", "reader@example.com")
            with(csrf())
        }.andExpect { status { isOk() } }
        mvc.post("/register") {
            param("email", "READER@example.com")
            with(csrf())
        }
        val url = URI("http://${mail.host}:${mail.getMappedPort(8025)}/api/v1/message/latest").toURL()
        val link = Regex("http://localhost:9000/register/finish#[a-f0-9]{64}")
        await().atMost(10, TimeUnit.SECONDS).ignoreExceptions().until { link.containsMatchIn(url.readText()) }
        await().until { delivery.threadPoolExecutor.completedTaskCount >= 2L }
        val inbox = URI("http://${mail.host}:${mail.getMappedPort(8025)}/api/v1/messages").toURL()
        assertEquals(1, Regex("\"total\"\\s*:\\s*([0-9]+)").find(inbox.readText())?.groupValues?.get(1)?.toInt())
        val uri = URI(requireNotNull(link.find(url.readText())).value)
        repeat(2) {
            mvc.get(uri.path).andExpect {
                status { isOk() }
                header { string("Referrer-Policy", "no-referrer") }
            }
        }
        mvc.post(uri.path) {
            with(csrf())
            param("token", uri.fragment)
            param("password", "Aa1!" + "я".repeat(40))
        }.andExpect {
            model { attributeHasFieldErrors("credentials", "password") }
            content { string(org.hamcrest.Matchers.containsString("at most 72 Latin characters")) }
        }
        fun finish() = mvc.post(uri.path) {
            with(csrf())
            param("token", uri.fragment)
            param("password", "1234567!Qq")
        }.andReturn().response.redirectedUrl
        assertEquals("/login?registered", finish())
        assertEquals("/register?invalid", finish())
        assertFalse(output.all.contains(uri.fragment))
        assertFalse(output.all.contains("1234567!Qq"))
    }

    companion object {
        @Container
        @JvmStatic
        val mail = GenericContainer("axllent/mailpit:v1.27.8").withExposedPorts(1025, 8025)

        @DynamicPropertySource
        @JvmStatic
        fun smtp(properties: DynamicPropertyRegistry) {
            properties.add("spring.mail.host") { mail.host }
            properties.add("spring.mail.port") { mail.getMappedPort(1025) }
        }
    }
}
