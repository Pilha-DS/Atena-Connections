/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.discovery

import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/**
 * mDNS discovery for desktop (Linux/Windows/macOS).
 *
 * It advertises this app's embedded peer server and watches for the same
 * service type. Discovery alone grants nothing: the pairing token is checked
 * by the server on every request.
 */
class JmDnsPeerDiscovery(
    private val deviceId: String,
    private val deviceName: String,
    private val port: Int,
    private val registry: PeerRegistry,
    override val serviceType: String = DEFAULT_SERVICE_TYPE,
    private val onDiscovered: ((DiscoveredPeer) -> Unit)? = null
) : PeerDiscovery {

    private val log = LoggerFactory.getLogger(JmDnsPeerDiscovery::class.java)
    private val running = AtomicBoolean(false)
    private var jmdns: JmDNS? = null

    @Synchronized
    override fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val address = lanIpv4() ?: InetAddress.getLocalHost()
            val dns = JmDNS.create(address, deviceName)
            jmdns = dns
            val info = ServiceInfo.create(
                serviceType,
                "atena-sdk-$deviceId",
                port,
                0,
                0,
                mapOf(
                    "deviceId" to deviceId,
                    "deviceName" to deviceName,
                    "version" to VERSION
                )
            )
            dns.registerService(info)
            dns.addServiceListener(serviceType, listener)
            log.info("mDNS advertising {} on {}:{}", deviceName, address.hostAddress, port)
        } catch (error: Exception) {
            running.set(false)
            log.warn("mDNS unavailable: {}", error.message)
        }
    }

    private fun lanIpv4(): InetAddress? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList()
            ?.asSequence()
            ?.filter { it.isUp && !it.isLoopback && !VIRTUAL_IFACE.matches(it.name) }
            ?.flatMap { it.inetAddresses.toList().asSequence() }
            ?.filterIsInstance<java.net.Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
    }.getOrNull()

    private val listener = object : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) {
            jmdns?.requestServiceInfo(event.type, event.name, 1500)
        }

        override fun serviceRemoved(event: ServiceEvent) {
            val peerId = event.info?.getPropertyString("deviceId") ?: return
            if (peerId == deviceId) return
            registry.remove(peerId)
            log.info("peer left: {}", peerId)
        }

        override fun serviceResolved(event: ServiceEvent) {
            val info = event.info ?: return
            val peerId = info.getPropertyString("deviceId") ?: return
            if (peerId == deviceId) return
            val host = info.inetAddresses.firstOrNull()?.hostAddress
                ?: info.hostAddresses.firstOrNull()
                ?: return
            val peerPort = if (info.port > 0) info.port else port
            val name = info.getPropertyString("deviceName") ?: peerId
            val peer = DiscoveredPeer(
                deviceId = peerId,
                deviceName = name,
                host = host,
                port = peerPort
            )
            registry.upsert(peer)
            onDiscovered?.invoke(peer)
            log.info("peer found: {} at {}:{}", name, host, peerPort)
        }
    }

    @Synchronized
    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching {
            jmdns?.unregisterAllServices()
            jmdns?.close()
        }
        jmdns = null
    }

    companion object {
        const val DEFAULT_SERVICE_TYPE = "_atena-sync._tcp.local."
        private const val VERSION = "0.1.0"
        private val VIRTUAL_IFACE =
            Regex("""^(docker\d*|br-.+|veth.+|virbr\d*|tun\d*|tap\d*|wg\d*|zt.+)$""", RegexOption.IGNORE_CASE)
    }
}
