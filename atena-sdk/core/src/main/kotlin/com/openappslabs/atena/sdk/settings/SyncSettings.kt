/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.settings

import com.openappslabs.atena.sdk.engine.SyncMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

/**
 * The methods an app enabled and the credentials of each one.
 *
 * It is a **set**, not a choice: embedded + service + hub at the same time is
 * a valid (and tested) configuration.
 */
@Serializable
data class SyncSettings(
    val modes: Set<SyncMode> = setOf(SyncMode.EMBEDDED),
    val deviceId: String = "",
    val deviceName: String = "",
    val embedded: EmbeddedSettings = EmbeddedSettings(),
    val service: ServiceSettings = ServiceSettings(),
    val hub: HubSettings = HubSettings()
) {
    fun normalized(): SyncSettings = copy(
        modes = if (modes.isEmpty()) setOf(SyncMode.EMBEDDED) else modes,
        deviceId = deviceId.ifBlank { newDeviceId() }
    )
}

@Serializable
data class EmbeddedSettings(
    /** Each app picks its own port: two embedded apps on one device must not clash. */
    val port: Int = 18766,
    /** Pairing secret of the embedded server; generated on first use. */
    val pairingToken: String = "",
    /** `host:port` typed by the user when mDNS/NSD is blocked. */
    val manualPeers: List<String> = emptyList()
)

@Serializable
data class ServiceSettings(
    val baseUrl: String = "http://127.0.0.1:18765",
    val token: String = ""
)

@Serializable
data class HubSettings(
    val baseUrl: String = "",
    /** Token per appliance; login is done once and stored here. */
    val token: String = "",
    val username: String = "",
    val label: String = ""
)

/** A `host:port` from the settings, or `null` when it is not valid. */
fun String.toHostPort(): Pair<String, Int>? {
    val trimmed = trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
    val host = trimmed.substringBefore(':')
    val port = trimmed.substringAfter(':', "").toIntOrNull()
    return if (host.isNotBlank() && port != null && port in 1..65535) host to port else null
}

/**
 * JSON-file persistence next to the app's own data. Atomic writes only; a
 * corrupt file is ignored and rebuilt from defaults instead of crashing the app.
 */
class SyncSettingsStore(private val file: Path) {

    private val log = LoggerFactory.getLogger(SyncSettingsStore::class.java)
    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun load(): SyncSettings = synchronized(lock) {
        if (!Files.isRegularFile(file)) return@synchronized SyncSettings().normalized()
        runCatching {
            json.decodeFromString(SyncSettings.serializer(), Files.readString(file, Charsets.UTF_8)).normalized()
        }.onFailure {
            log.warn("unreadable sync settings at {}: {}", file, it.message)
        }.getOrDefault(SyncSettings().normalized())
    }

    fun save(settings: SyncSettings): SyncSettings = synchronized(lock) {
        val normalized = settings.normalized()
        runCatching {
            Files.createDirectories(file.parent)
            val tmp = Files.createTempFile(file.parent, ".sync-", ".json")
            Files.write(tmp, json.encodeToString(SyncSettings.serializer(), normalized).toByteArray(Charsets.UTF_8))
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { log.warn("could not write sync settings at {}: {}", file, it.message) }
        normalized
    }

    fun update(transform: (SyncSettings) -> SyncSettings): SyncSettings = save(transform(load()))

    fun ensureDevice(): SyncSettings = load().let { settings ->
        if (settings.deviceId.isBlank()) save(settings.copy(deviceId = newDeviceId())) else settings
    }
}

private val RANDOM = SecureRandom()
private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

/** Opaque id in the protocol's shape: `atena_` + 26 lowercase alphanumerics. */
fun newDeviceId(): String = buildString {
    append("atena_")
    repeat(26) { append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]) }
}

/** A pairing secret for embedded mode; long enough to not be guessed. */
fun newPairingToken(): String = buildString {
    append("atena_pair_")
    repeat(40) { append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]) }
}
