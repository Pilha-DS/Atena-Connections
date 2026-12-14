/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.state

import kotlinx.serialization.Serializable

/**
 * Standard lifecycle of every sync component (SDK, embedded node, daemon,
 * hub client).
 *
 * - STOPPED: everything closed; no discovery, listener, sync or processing.
 * - STANDBY: lightweight availability only; receives events and requests but
 *   does not run full sync rounds continuously.
 * - ACTIVE: real work is running; heavy resources are acquired on demand.
 * - WAITING: work is pending but a condition (network policy, unavailable
 *   peer/hub, OS restriction) prevents it; pending data stays persisted and
 *   retries are event/backoff driven.
 */
enum class OperationalState {
    STOPPED,
    STANDBY,
    ACTIVE,
    WAITING
}

/** Why a component left STANDBY/STOPPED, shown in diagnostics. */
enum class ActivationReason(val id: String) {
    APP_CHANGE("app_change"),
    PEER_REQUEST("peer_request"),
    REMOTE_CHANGE("remote_change"),
    NETWORK_AVAILABLE("network_available"),
    PEER_DISCOVERED("peer_discovered"),
    CONNECTION_RECOVERED("connection_recovered"),
    SYNC_AVAILABLE("sync_available"),
    HUB_NOTIFICATION("hub_notification"),
    APP_OPENED("app_opened"),
    MANUAL_REQUEST("manual_request"),
    PERIODIC_RECONCILE("periodic_reconcile"),
    LIFECYCLE_RESUME("lifecycle_resume")
}

/** Immutable snapshot for UI/diagnostics. */
@Serializable
data class ComponentStatus(
    val state: String = OperationalState.STOPPED.name,
    val selectedMethod: String? = null,
    val selectedTransport: String? = null,
    val selectionReason: String = "",
    val lastActivationReason: String = "",
    val lastSyncAt: Long = 0L,
    val pendingChanges: Int = 0,
    val lastError: String? = null,
    val bytesSent: Long = 0L,
    val bytesReceived: Long = 0L,
    val transitionCount: Long = 0L,
    val networkReason: String? = null,
    val networkDetail: String? = null,
    /** Security Core state (SECURE, KEY_EXPIRED, DEVICE_REVOKED...), null when security is disabled. */
    val securityState: String? = null
)

data class StateTransition(
    val from: OperationalState,
    val to: OperationalState,
    val at: Long,
    val reason: String
)
