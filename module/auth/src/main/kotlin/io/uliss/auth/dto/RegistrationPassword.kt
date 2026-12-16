package io.uliss.auth.dto

import io.uliss.validation.annotation.Password

data class RegistrationPassword(@Password val password: String = "") {
    override fun toString() = "RegistrationPassword()"
}
