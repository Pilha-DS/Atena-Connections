/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import kotlinx.serialization.Serializable
import java.nio.file.Path

@Serializable
data class ApStatus(
    val implemented: Boolean = false,
    val active: Boolean = false,
    val ssid: String = "",
    val channel: Int = 0,
    val interfaceName: String = "",
    val host: String = "",
    val reason: String = ""
)

/**
 * Android cannot host the private AP: `startSoftAp` is not part of the public
 * SDK and `LocalOnlyHotspot` does not let the app pick SSID/passphrase and has
 * no internet upstream. The phone is the *client* side — see [ApSuggestion].
 *
 * Keeping the same surface as the Linux host lets the HTTP API and the UI stay
 * identical on both platforms; the API reports `implemented = false`.
 */
class ApManager(@Suppress("UNUSED_PARAMETER") dataDir: Path) {

    fun status(): ApStatus = ApStatus(
        implemented = false,
        active = false,
        reason = "Android não expõe soft AP com SSID/senha próprios; use o PC como anfitrião"
    )

    @Suppress("UNUSED_PARAMETER")
    fun up(creds: ApCredentials, channelOverride: Int? = null): ApStatus = status()

    fun down(): ApStatus = status()

    companion object {
        const val AP_IFACE = "atena-ap"
        const val DEFAULT_SUBNET = "10.42.0"

        /** Gateway the paired device gets once it joins the PC's private AP. */
        fun hostAddress(): String = "$DEFAULT_SUBNET.1"
    }
}
