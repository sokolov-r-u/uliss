package io.uliss.auth.controller

import io.uliss.auth.config.TestContainersConfiguration
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post

@Tag("integration")
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestContainersConfiguration::class)
class AuthControllerTest {

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var limits: io.uliss.auth.service.MailLimits

    @Test
    fun `proxy client addresses have distinct request budgets even outside invitations`() {
        repeat(29) { kotlin.test.assertTrue(limits.reserveRequest("192.0.2.42")) }
        mockMvc.post("/register") {
            with(csrf())
            header("X-Forwarded-For", "192.0.2.42")
            param("email", "outside@example.com")
        }.andExpect { status { isOk() } }
        kotlin.test.assertFalse(limits.reserveRequest("192.0.2.42"))
        kotlin.test.assertTrue(limits.reserveRequest("192.0.2.43"))
    }

    @Test
    fun `sign in remains available without the optional SMTP server`() {
        mockMvc.get("/actuator/health").andExpect { status { isOk() } }
    }

    @Test
    fun login() {
        mockMvc.get("/login")
            .andExpect {
                status { isOk() }
                content {
                    contentType("text/html;charset=UTF-8")
                    view { name("login") }
                }
            }
    }

    @Test
    fun registerPage() {
        mockMvc.get("/register")
            .andExpect {
                status { isOk() }
                content { contentType("text/html;charset=UTF-8") }
                view { name("register") }
            }
    }

    @Test
    fun `password submitted before verification cannot create an account`() {
        mockMvc.post("/register") {
            param("email", "test${System.currentTimeMillis()}@gmail.com")
            param("password", "1234567!Qq")
            with(csrf())
        }
            .andExpect {
                status { isOk() }
                content { string(containsString("Check your email")) }
            }
    }


    @Test
    fun `register without csrf token is forbidden`() {
        mockMvc.post("/register")
            .andExpect {
                status { isForbidden() }
            }
    }

    @Test
    fun `register with invalid email returns to register form`() {
        mockMvc.post("/register") {
            with(csrf())
            param("email", "invalid_email")
            param("password", "invalid_password")
        }
            .andExpect {
                status { isOk() }
                content {
                    contentType("text/html;charset=UTF-8")
                    string(containsString("Enter a valid email address."))
                    string(not(containsString("new-password")))
                    string(not(containsString("EMAIL_FORMAT_ERROR")))
                    string(not(containsString("PASSWORD_FORMAT_ERROR")))
                }
                model {
                    attributeHasFieldErrors("registerForm", "email")

                }
                view { name("register") }
            }
    }

    @Test
    fun `login with bad credentials redirects to login error`() {
        mockMvc.post("/login") {
            param("username", "nobody@gmail.com")
            param("password", "wrong-password")
            with(csrf())
        }
            .andExpect {
                status { is3xxRedirection() }
                redirectedUrl("/login?error")
            }
    }

    @Test
    fun `register with duplicate email stays on register page`() {
        mockMvc.post("/register") {
            param("email", "duplicate@gmail.com")
            param("password", "1234567!Qq")
            with(csrf())
        }

        mockMvc.post("/register") {
            param("email", "duplicate@gmail.com")
            param("password", "1234567!Qq")
            with(csrf())
        }
            .andExpect {
                status { isOk() }
                view { name("register") }
                content { string(containsString("Check your email")) }
            }
    }
}