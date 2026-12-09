/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.model

import kotlinx.serialization.Serializable

// Wire models of the hub's remote-P2P endpoints (/api/v1/presence, rendezvous
// and relay). They mirror the hub DTOs; kept here so a client does not depend
// on the hub's module.

@Serializable
data class PresenceRequest(
    val deviceId: String = "",
    val deviceName: String = "",
    val lanHost: String = "",
    val lanPort: Int = 0,
    val endpoint: String = "",
    val apRole: String = "none",
    val capabilities: List<String> = emptyList(),
    val ttlSeconds: Int = 120
)

@Serializable
data class PresenceDto(
    val deviceId: String = "",
    val deviceName: String = "",
    val lanHost: String = "",
    val lanPort: Int = 0,
    val endpoint: String = "",
    val apRole: String = "none",
    val capabilities: List<String> = emptyList(),
    val lastSeenAt: Long = 0L,
    val expiresAt: Long = 0L
)

@Serializable
data class PresenceResponse(
    val devices: List<PresenceDto> = emptyList(),
    val serverTime: Long = 0L
)

@Serializable
data class RendezvousOfferRequest(
    val fromDeviceId: String = "",
    val toDeviceId: String = "",
    val lanHost: String = "",
    val lanPort: Int = 0,
    val ttlSeconds: Int = 60
)

@Serializable
data class RendezvousOfferResponse(
    val rendezvousId: String = "",
    val expiresAt: Long = 0L
)

@Serializable
data class RendezvousAnswerRequest(
    val deviceId: String = "",
    val lanHost: String = "",
    val lanPort: Int = 0
)

@Serializable
data class RendezvousDto(
    val rendezvousId: String = "",
    val fromDeviceId: String = "",
    val toDeviceId: String = "",
    val lanHost: String = "",
    val lanPort: Int = 0,
    val answerHost: String = "",
    val answerPort: Int = 0,
    val answered: Boolean = false,
    val expiresAt: Long = 0L
)

@Serializable
data class RelayFrameRequest(
    val fromDeviceId: String = "",
    val toDeviceId: String = "",
    val kind: String = "frame",
    val payload: String = "",
    val ttlSeconds: Int = 120
)

@Serializable
data class RelayFrameDto(
    val seq: Long = 0L,
    val fromDeviceId: String = "",
    val toDeviceId: String = "",
    val kind: String = "frame",
    val payload: String = "",
    val createdAt: Long = 0L
)

@Serializable
data class RelayFramesResponse(
    val frames: List<RelayFrameDto> = emptyList(),
    val serverTime: Long = 0L
)

/** Body of an `appreq` relay frame: one AppTransport operation. */
@Serializable
data class RelayAppRequest(
    val id: String = "",
    /** `list`, `pull` or `push`. */
    val op: String = "",
    val appId: String = "",
    val atenaId: String = "",
    val snapshot: AppStreamDto? = null,
    /** Inbox the responder must answer to; the requester's own relay inbox. */
    val replyTo: String = ""
)

/** Body of the matching `appres` relay frame. */
@Serializable
data class RelayAppResponse(
    val id: String = "",
    val ok: Boolean = false,
    val error: String = "",
    val list: List<AppStreamSummaryDto> = emptyList(),
    val snapshot: AppStreamDto? = null,
    val pushed: Boolean = false
)
