/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * One universal stream of Atena Protocol v1.
 *
 * `data` is opaque to every server: the app that owns `contract` decides what
 * goes inside. The daemon and the hub only compare clocks and store bytes.
 */
@Serializable
data class AppStreamDto(
    val appId: String = "",
    val atenaId: String = "",
    val contract: String = "",
    val revision: Long = 0L,
    val updatedAt: Long = 0L,
    val serverTime: Long = 0L,
    val originDeviceId: String = "",
    val deleted: Boolean = false,
    /** The snapshot itself; `null` on a tombstone. */
    val data: JsonElement? = null,
    /** LEGACY, MIGRATING or SECURE; additive, defaults preserve v1 behavior. */
    val securityProfile: String = "LEGACY",
    /** 0 for plaintext v1 snapshots, 2 for secure envelope v2. */
    val securityVersion: Int = 0
)

/** Stream metadata without the payload, used by lists and by convergence. */
@Serializable
data class AppStreamSummaryDto(
    val appId: String = "",
    val atenaId: String = "",
    val contract: String = "",
    val revision: Long = 0L,
    val updatedAt: Long = 0L,
    val sizeBytes: Long = 0L,
    /** Needed to settle equal clocks without a second request. */
    val originDeviceId: String = "",
    val deleted: Boolean = false,
    val serverTime: Long = 0L,
    val securityProfile: String = "LEGACY",
    val securityVersion: Int = 0
)

@Serializable
data class AppStreamListResponse(
    val streams: List<AppStreamSummaryDto> = emptyList()
)

/**
 * A push. [baseRevision] is optional: when it is present and differs from the
 * stored revision, the server answers 409 with the winning snapshot so the app
 * can merge under its own contract instead of blindly losing.
 */
@Serializable
data class AppStreamPushRequest(
    val contract: String = "",
    val updatedAt: Long = 0L,
    val baseRevision: Long? = null,
    val originDeviceId: String = "",
    val force: Boolean = false,
    val data: JsonElement? = null,
    /** Optional idempotency key for conflict-aware devices; ignored by servers. */
    val operationId: String = "",
    val securityProfile: String = "LEGACY",
    val securityVersion: Int = 0
)

/** A 409 carries the winner, so the app merges without a second request. */
@Serializable
data class AppStreamConflictResponse(
    val error: String,
    val snapshot: AppStreamDto
)

@Serializable
data class AppBlobDto(
    val appId: String = "",
    val atenaId: String = "",
    val name: String = "",
    val hash: String = "",
    val size: Long = 0L,
    val contentType: String = "application/octet-stream",
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L,
    val deleted: Boolean = false
)

@Serializable
data class AppBlobListResponse(
    val appId: String = "",
    val atenaId: String = "",
    val blobs: List<AppBlobDto> = emptyList()
)

@Serializable
data class ErrorResponse(
    val error: String
)

@Serializable
data class OkResponse(
    val ok: Boolean = true
)
