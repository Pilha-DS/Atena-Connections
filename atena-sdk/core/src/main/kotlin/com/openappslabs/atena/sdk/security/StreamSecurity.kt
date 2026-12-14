/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.security

import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.model.AppStreamPushRequest
import com.openappslabs.atena.security.EnvelopeValidator
import com.openappslabs.atena.security.SecurityProfile
import kotlinx.serialization.json.JsonElement

/** Result of checking an incoming snapshot against the stream security state. */
enum class StreamSecurityCheck {
    OK,
    DOWNGRADE_REJECTED,
    INVALID_SECURE_ENVELOPE
}

/**
 * Protocol-side profile/envelope validation shared by the local store and
 * peer server. It never decrypts or holds keys: it only rejects profile
 * downgrade and malformed secure envelopes, exactly like the Hub/Sync.
 */
object StreamSecurity {
    const val LEGACY: String = "LEGACY"
    const val MIGRATING: String = "MIGRATING"
    const val SECURE: String = "SECURE"
    const val ENVELOPE_VERSION: Int = 2

    fun parseProfile(raw: String?): SecurityProfile? = try {
        if (raw.isNullOrBlank()) SecurityProfile.LEGACY else SecurityProfile.parse(raw)
    } catch (_: Exception) {
        null
    }

    fun check(
        existingProfileRaw: String?,
        existingVersion: Int,
        incomingProfileRaw: String?,
        incomingVersion: Int,
        data: JsonElement?
    ): StreamSecurityCheck {
        val incomingProfile = parseProfile(incomingProfileRaw) ?: return StreamSecurityCheck.DOWNGRADE_REJECTED
        val existingProfile = parseProfile(existingProfileRaw) ?: SecurityProfile.LEGACY
        val problem = EnvelopeValidator.validateIncoming(
            existingProfile = existingProfile,
            existingVersion = existingVersion.coerceAtLeast(0),
            incomingProfile = incomingProfile,
            incomingVersion = incomingVersion.coerceAtLeast(0),
            data = data
        )
        return when (problem) {
            null -> StreamSecurityCheck.OK
            "security downgrade rejected" -> StreamSecurityCheck.DOWNGRADE_REJECTED
            else -> StreamSecurityCheck.INVALID_SECURE_ENVELOPE
        }
    }

    fun check(existing: AppStreamDto?, request: AppStreamPushRequest): StreamSecurityCheck =
        check(
            existingProfileRaw = existing?.securityProfile,
            existingVersion = existing?.securityVersion ?: 0,
            incomingProfileRaw = request.securityProfile,
            incomingVersion = request.securityVersion,
            data = request.data
        )

    fun errorMessage(result: StreamSecurityCheck): String? = when (result) {
        StreamSecurityCheck.OK -> null
        StreamSecurityCheck.DOWNGRADE_REJECTED -> "security downgrade rejected"
        StreamSecurityCheck.INVALID_SECURE_ENVELOPE -> "invalid secure envelope"
    }
}
