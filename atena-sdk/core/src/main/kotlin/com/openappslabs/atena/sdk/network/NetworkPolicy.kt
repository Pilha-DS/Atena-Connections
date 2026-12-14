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

/** Where an endpoint lives, independent of the device's default route. */
enum class NetworkScope {
    /** Same device: `localhost`, `127.0.0.0/8`, `::1`. Never uses mobile data. */
    LOOPBACK,

    /** Private/LAN/AP/link-local address or `.local` name. Never uses mobile data. */
    LOCAL,

    /** Anything else, including public hostnames and public IPs. */
    REMOTE
}

/**
 * Endpoint classification used before any connection. The default route only
 * says how the OS reaches the internet: a P2P LAN/AP peer or the Atena Sync
 * daemon on the same machine/LAN may still be reachable when the default
 * route is cellular. Only [NetworkScope.REMOTE] inherits the network policy.
 */
object NetworkEndpoints {
    fun scopeOf(url: String): NetworkScope {
        val host = hostOf(url)
        return when {
            isLoopback(host) -> NetworkScope.LOOPBACK
            isLocal(host) -> NetworkScope.LOCAL
            else -> NetworkScope.REMOTE
        }
    }

    /** True for loopback or private/LAN/AP endpoints, which do not spend mobile data. */
    fun isLocallyReachable(url: String): Boolean = scopeOf(url) != NetworkScope.REMOTE

    fun hostOf(url: String): String {
        var value = url.trim()
        val scheme = value.indexOf("://")
        if (scheme >= 0) value = value.substring(scheme + 3)
        value = value.substringBefore('/').substringBefore('?').substringBefore('#')
        val at = value.lastIndexOf('@')
        if (at >= 0) value = value.substring(at + 1)
        if (value.startsWith("[")) {
            return value.substringAfter('[').substringBefore(']').lowercase().substringBefore('%')
        }
        // Unbracketed IPv6 literal (multiple colons) has no port suffix.
        if (value.count { it == ':' } > 1) {
            return value.lowercase().substringBefore('%')
        }
        return value.substringBefore(':').lowercase().trimEnd('.')
    }

    fun isLoopback(host: String): Boolean {
        val value = host.trim().lowercase().trimEnd('.')
        if (value == "localhost" || value.endsWith(".localhost") ||
            value == "localhost.localdomain" || value == "ip6-localhost"
        ) {
            return true
        }
        val octets = ipv4Octets(value)
        if (octets != null) return octets[0] == 127
        val mapped = ipv4Mapped(value)
        if (mapped != null) return mapped[0] == 127
        return value == "::1" || value == "0:0:0:0:0:0:0:1" || value == "::"
    }

    fun isLocal(host: String): Boolean {
        val value = host.trim().lowercase().trimEnd('.')
        val octets = ipv4Octets(value) ?: ipv4Mapped(value)
        if (octets != null) {
            return when {
                octets[0] == 10 -> true
                octets[0] == 172 && octets[1] in 16..31 -> true
                octets[0] == 192 && octets[1] == 168 -> true
                octets[0] == 169 && octets[1] == 254 -> true
                else -> false
            }
        }
        if (value == "::" || value == "::1") return true
        // Only IPv6 literals can be classified by prefix; otherwise a public
        // hostname like "fd.example.com" would be mistaken for a local one.
        if (value.contains(':')) {
            if (value.startsWith("fc") || value.startsWith("fd")) return true
            if (value.startsWith("fe8") || value.startsWith("fe9") ||
                value.startsWith("fea") || value.startsWith("feb")
            ) {
                return true
            }
        }
        return value.endsWith(".local")
    }

    private fun ipv4Octets(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val values = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || part.any { !it.isDigit() }) return null
            val number = part.toIntOrNull() ?: return null
            if (number !in 0..255) return null
            values[i] = number
        }
        return values
    }

    private fun ipv4Mapped(host: String): IntArray? {
        val prefix = "::ffff:"
        if (!host.startsWith(prefix)) return null
        val tail = host.removePrefix(prefix)
        return ipv4Octets(tail)
    }
}

/**
 * Central policy gate. Every component must ask [checkEndpoint] (or [check]
 * when the endpoint is known to be remote) before opening a connection and
 * again before a transfer, so a Wi-Fi → mobile migration in the middle of an
 * operation suspends it instead of spending data.
 */
class NetworkGate(
    private val policy: () -> NetworkPolicy = { NetworkPolicy.WIFI_ONLY },
    private val facts: NetworkFactsProvider = NetworkFactsProvider { NetworkFacts.UNKNOWN }
) {
    fun currentPolicy(): NetworkPolicy = policy()

    fun currentFacts(): NetworkFacts = facts.current()

    fun check(): NetworkDecision = evaluate(currentFacts(), currentPolicy())

    /**
     * Decision for a concrete URL. Loopback and LAN/AP traffic stay allowed
     * even when the default route is blocked/cellular; remote endpoints are
     * still subject to the full network policy.
     */
    fun checkEndpoint(url: String): NetworkDecision = when (NetworkEndpoints.scopeOf(url)) {
        NetworkScope.LOOPBACK, NetworkScope.LOCAL -> NetworkDecision.ALLOWED
        NetworkScope.REMOTE -> check()
    }

    /** Synchronous predicate for callers that only need yes/no. */
    fun allowed(): Boolean = check().allowed

    /** Endpoint-aware variant used by clients that know the destination URL. */
    fun allowsEndpoint(url: String): Boolean = checkEndpoint(url).allowed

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
