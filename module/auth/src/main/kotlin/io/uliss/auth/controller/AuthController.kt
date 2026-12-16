package io.uliss.auth.controller

import io.uliss.auth.dto.RegistrationEmail
import io.uliss.auth.dto.RegistrationPassword
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.RequestParam
import io.uliss.auth.service.RegistrationService
import jakarta.validation.Valid
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.validation.BindingResult
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PostMapping

@Controller
class AuthController(
    private val registration: RegistrationService
) {

    @GetMapping("/login")
    fun login(model: Model): String {
        model.addAttribute(FORM_ATTRIBUTE, RegistrationEmail(email = ""))
        return "login"
    }

    @GetMapping("/register")
    fun registerPage(model: Model): String {
        model.addAttribute(FORM_ATTRIBUTE, RegistrationEmail(email = ""))
        return "register"
    }

    @PostMapping("/register")
    fun register(
        @Valid @ModelAttribute(FORM_ATTRIBUTE) form: RegistrationEmail,
        bindingResult: BindingResult,
        model: Model,
        request: HttpServletRequest
    ): String {
        if (bindingResult.hasErrors()) {
            return "register"
        }
        model.addAttribute("delay", registration.request(form.email, request.remoteAddr))
        model.addAttribute("sent", true)
        return "register"
    }

    @GetMapping("/register/finish")
    fun finishPage(model: Model, response: HttpServletResponse): String {
        response.setHeader("Referrer-Policy", "no-referrer")
        model.addAttribute("credentials", RegistrationPassword())
        return "finish"
    }

    @PostMapping("/register/finish")
    fun finish(
        @Valid @ModelAttribute("credentials") credentials: RegistrationPassword,
        errors: BindingResult,
        @RequestParam token: String,
        model: Model,
        response: HttpServletResponse
    ): String {
        response.setHeader("Referrer-Policy", "no-referrer")
        if (errors.hasErrors()) {
            model.addAttribute("retryToken", token)
            return "finish"
        }
        return if (registration.finish(token, credentials.password)) "redirect:/login?registered"
        else "redirect:/register?invalid"
    }

    private companion object {
        const val FORM_ATTRIBUTE = "registerForm"
    }
}
