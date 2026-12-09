/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.selection

/**
 * Facts about the interface a lane would really use — not "the phone has
 * mobile data on". A local AP lane is unmetered even when the phone's default
 * route is cellular, and that distinction is the whole point of this type.
 */
data class NetworkFacts(
    /** Interface the traffic leaves through, e.g. `wlp63s0`, `wlan0`, `rmnet0`. */
    val interfaceName: String? = null,
    val wifi: Boolean = false,
    val cellular: Boolean = false,
    /** OS says the network is metered (Android `NET_CAPABILITY_NOT_METERED`). */
    val metered: Boolean = false
) {
    /** Only a metered/cellular route is available. */
    val isCellularOnly: Boolean get() = cellular && !wifi

    /** Heavy content must wait for a lane where it costs nothing. */
    val allowsHeavy: Boolean get() = !cellular && !metered

    companion object {
        val UNKNOWN = NetworkFacts()
    }
}

/** Reads the current network facts from the platform. */
fun interface NetworkFactsProvider {
    fun current(): NetworkFacts
}
