/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.model

import kotlinx.serialization.Serializable

/** What a client can discover before it has a token. */
@Serializable
data class SignupModeResponse(
    val signup: String = "controlled",
    val passwordMin: Int = 10,
    val serverTime: Long = 0L
)

@Serializable
data class AuthRequest(
    val username: String = "",
    val password: String = "",
    /** Free label for the token ("celular", "notebook"); shown in the admin. */
    val label: String = ""
)

@Serializable
data class AuthResponse(
    /** Shown exactly once; only its SHA-256 is stored. */
    val token: String = "",
    val userId: Long = 0L,
    val username: String = "",
    val label: String = "",
    val serverTime: Long = 0L
)

@Serializable
data class MeResponse(
    val userId: Long = 0L,
    val username: String = "",
    val role: String = "",
    val streams: Int = 0,
    val tokens: Int = 0,
    val signup: String = "controlled",
    val serverTime: Long = 0L
)

/** Login/registration outcome; a failure carries the server message. */
sealed interface AuthResult {
    data class Success(val auth: AuthResponse) : AuthResult
    data class Failure(val message: String, val status: Int = 0) : AuthResult
}
