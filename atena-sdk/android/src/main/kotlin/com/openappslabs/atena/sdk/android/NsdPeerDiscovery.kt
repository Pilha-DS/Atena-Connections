/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.android

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.openappslabs.atena.sdk.discovery.DiscoveredPeer
import com.openappslabs.atena.sdk.discovery.PeerDiscovery
import com.openappslabs.atena.sdk.discovery.PeerRegistry
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * NSD (Android's mDNS) discovery for embedded mode.
 *
 * Registers this app's peer server and resolves the other devices running the
 * same service. The service type is app-specific (`_atena-sync._tcp` by
 * default), so two embedded apps do not need to know each other beforehand.
 */
class NsdPeerDiscovery(
    private val context: Context,
    private val deviceId: String,
    private val deviceName: String,
    private val port: Int,
    private val registry: PeerRegistry,
    override val serviceType: String = DEFAULT_SERVICE_TYPE,
    private val onDiscovered: ((DiscoveredPeer) -> Unit)? = null
) : PeerDiscovery {

    private val log = LoggerFactory.getLogger(NsdPeerDiscovery::class.java)
    private val running = AtomicBoolean(false)
    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null

    @Synchronized
    override fun start() {
        if (!running.compareAndSet(false, true)) return
        val manager = nsdManager ?: run {
            log.warn("NSD is not available on this device")
            running.set(false)
            return
        }
        register(manager)
        discover(manager)
    }

    private fun register(manager: NsdManager) {
        val info = NsdServiceInfo().apply {
            serviceName = "atena-sdk-$deviceId"
            serviceType = serviceType
            port = this@NsdPeerDiscovery.port
            setAttribute("deviceId", deviceId)
            setAttribute("deviceName", deviceName)
            localIpv4()?.let { setAttribute("lanHost", it) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                log.info("NSD advertising {}:{}", info.serviceName, this@NsdPeerDiscovery.port)
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                log.warn("NSD registration failed: {}", errorCode)
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        registration = listener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { log.warn("could not register NSD service: {}", it.message) }
    }

    private fun discover(manager: NsdManager) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                log.warn("NSD discovery failed to start: {}", errorCode)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceName == "atena-sdk-$deviceId") return
                runCatching {
                    manager.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            log.debug("NSD resolve failed for {}: {}", info.serviceName, errorCode)
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val peerId = info.attributes["deviceId"]?.toString(Charsets.UTF_8)
                                ?: info.serviceName
                            if (peerId == deviceId) return
                            val advertised = info.attributes["lanHost"]
                                ?.toString(Charsets.UTF_8)
                                ?.trim()
                            val host = advertised?.takeIf { it.isNotEmpty() && it.isUsableHost() }
                                ?: usableHost(info.host)
                                ?: return
                            val name = info.attributes["deviceName"]?.toString(Charsets.UTF_8)
                                ?: info.serviceName
                            val peer = DiscoveredPeer(
                                deviceId = peerId,
                                deviceName = name,
                                host = host,
                                port = info.port
                            )
                            registry.upsert(peer)
                            onDiscovered?.invoke(peer)
                            log.info("NSD peer found: {} at {}:{}", name, host, info.port)
                        }
                    })
                }.onFailure { log.debug("could not resolve NSD service: {}", it.message) }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                val peerId = info.attributes["deviceId"]?.toString(Charsets.UTF_8) ?: return
                registry.remove(peerId)
            }
        }
        discovery = listener
        runCatching { manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { log.warn("could not start NSD discovery: {}", it.message) }
    }

    @Synchronized
    override fun close() {
        if (!running.compareAndSet(true, false)) return
        val manager = nsdManager ?: return
        discovery?.let { runCatching { manager.stopServiceDiscovery(it) } }
        registration?.let { runCatching { manager.unregisterService(it) } }
        discovery = null
        registration = null
    }

    /** Wi-Fi/Ethernet IPv4, skipping loopback, link-local and virtual bridges. */
    private fun localIpv4(): String? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList()
            ?.asSequence()
            ?.filter { it.isUp && !it.isLoopback }
            ?.flatMap { it.inetAddresses.toList().asSequence() }
            ?.filterIsInstance<java.net.Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }.getOrNull()

    private fun String.isUsableHost(): Boolean =
        !startsWith("fe80:", ignoreCase = true) && !startsWith("[fe80:", ignoreCase = true)

    private fun usableHost(address: java.net.InetAddress?): String? = when {
        address == null -> null
        address is java.net.Inet6Address && address.isLinkLocalAddress -> null
        else -> address.hostAddress
    }

    companion object {
        /** Android's NSD expects the type without the `.local.` suffix. */
        const val DEFAULT_SERVICE_TYPE = "_atena-sync._tcp"
    }
}
