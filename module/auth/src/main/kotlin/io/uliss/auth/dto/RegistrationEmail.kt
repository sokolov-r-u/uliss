package io.uliss.auth.dto

import io.uliss.validation.annotation.Email

data class RegistrationEmail(@Email val email: String)
