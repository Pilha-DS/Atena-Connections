/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.network

import com.openappslabs.atena.sdk.selection.NetworkFacts
import com.openappslabs.atena.sdk.selection.NetworkFactsProvider
import kotlinx.serialization.Serializable

/**
 * Client-side network policy. Wi-Fi/LAN is the default; mobile data is OFF
 * unless the developer (or the user through the app) explicitly opts in.
 *
 * The most restrictive policy wins: an app can make the policy stricter, but
 * it can never enable mobile data on behalf of a user who disabled it. The
 * effective policy is therefore the intersection of the developer defaults
 * and the user's overrides.
 */
@Serializable
data class NetworkPolicy(
    /** Allow routes whose transport is cellular. OFF by default. */
    val allowMobileData: Boolean = false,
    /** Allow Wi-Fi/Ethernet that the OS marks as metered/tariffed. */
    val allowMetered: Boolean = false,
    /** Allow VPN or unclassified routes (their cost cannot be trusted). */
    val allowUnknown: Boolean = false,
    /** Allow a hotspot interface when it is clearly unmetered. */
    val allowHotspot: Boolean = true
) {
    /**
     * Intersects two policy layers. A flag is enabled only when both layers
     * enable it, which is exactly "the most restrictive policy prevails".
     */
    fun intersect(other: NetworkPolicy): NetworkPolicy = NetworkPolicy(
        allowMobileData = allowMobileData && other.allowMobileData,
        allowMetered = allowMetered && other.allowMetered,
        allowUnknown = allowUnknown && other.allowUnknown,
        allowHotspot = allowHotspot && other.allowHotspot
    )

    companion object {
        /** Wi-Fi/LAN only: mobile data, metered and unknown routes are denied. */
        val WIFI_ONLY = NetworkPolicy()
    }
}

/** Result of evaluating the policy against the live route. */
data class NetworkDecision(
    val allowed: Boolean,
    /** Stable machine-readable reason when blocked; `null` when allowed. */
    val reason: String? = null,
    /** Human-readable explanation for diagnostics/UI. */
    val detail: String = ""
) {
    companion object {
        val ALLOWED = NetworkDecision(allowed = true, reason = null, detail = "allowed")

        fun blocked(reason: String, detail: String): NetworkDecision =
            NetworkDecision(allowed = false, reason = reason, detail = detail)
    }
}

/**
 * Central policy gate. Every component must ask [check] before opening a
 * connection and again before a transfer, so a Wi-Fi → mobile migration in
 * the middle of an operation suspends it instead of spending data.
 */
class NetworkGate(
    private val policy: () -> NetworkPolicy = { NetworkPolicy.WIFI_ONLY },
    private val facts: NetworkFactsProvider = NetworkFactsProvider { NetworkFacts.UNKNOWN }
) {
    fun currentPolicy(): NetworkPolicy = policy()

    fun currentFacts(): NetworkFacts = facts.current()

    fun check(): NetworkDecision = evaluate(currentFacts(), currentPolicy())

    /** Synchronous predicate for callers that only need yes/no. */
    fun allowed(): Boolean = check().allowed

    companion object {
        fun evaluate(facts: NetworkFacts, policy: NetworkPolicy): NetworkDecision {
            val cellularOnly = facts.cellular && !facts.wifi && !facts.ethernet
            if (cellularOnly) {
                if (!policy.allowMobileData) {
                    return NetworkDecision.blocked(
                        "mobile_data_disabled",
                        "mobile data is disabled by policy"
                    )
                }
                // With mobile data explicitly enabled the cellular route is
                // allowed even though the OS marks it metered.
                return NetworkDecision.ALLOWED
            }
            if (facts.isUnknown) {
                if (!policy.allowUnknown) {
                    return NetworkDecision.blocked(
                        "network_unknown",
                        "network transport is unknown; treated as not free"
                    )
                }
                return NetworkDecision.ALLOWED
            }
            if (facts.vpn && !policy.allowUnknown) {
                return NetworkDecision.blocked(
                    "vpn_network_restricted",
                    "VPN route cost is unknown; disabled by policy"
                )
            }
            if (facts.hotspot && !policy.allowHotspot) {
                return NetworkDecision.blocked(
                    "hotspot_disabled",
                    "hotspot route is disabled by policy"
                )
            }
            if (facts.metered && !policy.allowMetered) {
                return NetworkDecision.blocked(
                    "metered_network_disabled",
                    "metered/tariffed network is disabled by policy"
                )
            }
            if (facts.cellular && !facts.wifi && !facts.ethernet) {
                return NetworkDecision.blocked(
                    "mobile_data_disabled",
                    "cellular-only route is disabled by policy"
                )
            }
            return NetworkDecision.ALLOWED
        }
    }
}

/** Thrown by a transport/method when the network policy denies the route. */
class NetworkBlockedException(
    val reason: String,
    message: String = reason
) : IllegalStateException(message)
