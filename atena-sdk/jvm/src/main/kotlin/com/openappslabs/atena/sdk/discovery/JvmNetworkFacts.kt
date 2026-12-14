/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.discovery

import com.openappslabs.atena.sdk.selection.NetworkFacts
import com.openappslabs.atena.sdk.selection.NetworkFactsProvider
import java.net.NetworkInterface

/**
 * Desktop network facts. Reads the live interface table instead of guessing
 * from the presence of a cellular device: an idle wwan0 must not cost the LAN
 * its score.
 *
 * "Up and not loopback" is not enough — a Docker bridge also qualifies — so
 * only interfaces that own the default route (or look like Wi-Fi / WWAN)
 * count for the classification.
 */
class JvmNetworkFacts(
    private val routeCommand: () -> String? = { readDefaultRoute() }
) : NetworkFactsProvider {

    override fun current(): NetworkFacts {
        val up = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
        }.getOrDefault(emptyList())

        val defaultInterface = parseRouteInterface(routeCommand())
        val chosen = up.firstOrNull { it.name == defaultInterface }
            ?: up.firstOrNull { !it.isVirtual && !it.isPointToPoint }
            ?: up.firstOrNull()

        val name = chosen?.name
        val cellular = name != null && (name.startsWith("wwan") || name.startsWith("rmnet") ||
            name.startsWith("cdc") || name.startsWith("ppp"))
        val wifi = name != null && (name.startsWith("wl") || name.startsWith("wlan") ||
            isWirelessInterface(name))
        val ethernet = name != null && !wifi && !cellular &&
            (name.startsWith("en") || name.startsWith("eth") || name.startsWith("eno") ||
                name.startsWith("ens") || name.startsWith("enp"))
        val vpn = name != null && (name.startsWith("tun") || name.startsWith("tap") ||
            name.startsWith("wg") || name.startsWith("tailscale"))
        return NetworkFacts(
            interfaceName = name,
            wifi = wifi,
            cellular = cellular,
            // Desktop has no OS metering flag; cellular is the proxy we have.
            metered = cellular,
            ethernet = ethernet,
            vpn = vpn
        )
    }

    private fun isWirelessInterface(name: String): Boolean =
        runCatching { java.nio.file.Files.exists(java.nio.file.Paths.get("/sys/class/net/$name/wireless")) }
            .getOrDefault(false)

    private fun parseRouteInterface(output: String?): String? {
        if (output.isNullOrBlank()) return null
        // `default via 192.168.0.1 dev wlp63s0 proto dhcp metric 600`
        val tokens = output.lineSequence().firstOrNull { it.startsWith("default ") }
            ?.split(' ').orEmpty()
        val index = tokens.indexOf("dev")
        return if (index >= 0) tokens.getOrNull(index + 1) else null
    }

    private companion object {
        fun readDefaultRoute(): String? = runCatching {
            val process = ProcessBuilder("ip", "route", "show", "default")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor()
            output
        }.getOrNull()
    }
}
