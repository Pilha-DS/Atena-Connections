/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 *
 * Atena Sync is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Atena Sync is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Atena Sync.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * Mirrors the desktop clipboard into [ClipboardService] and back.
 *
 * Wayland: `wl-paste --watch` runs a small generated script that drops the
 * payload in a spool directory; the daemon consumes it. This avoids reading a
 * 20 MB image on a timer while still reacting immediately to a copy.
 * X11: plain polling of `xclip`, which has no watch mode.
 *
 * Two guards keep two daemons from volleying one entry forever:
 * [recentlyApplied] remembers the hashes this process wrote, and
 * [ClipboardService.publish] refuses content identical to the newest row.
 *
 * Headless servers never start this: no display means no clipboard.
 */
class ClipboardWatcher(
    private val dataDir: Path,
    private val clipboard: ClipboardService,
    private val blobs: BlobStore,
    private val config: Config,
    private val scope: CoroutineScope,
    private val onLocalItem: (ClipboardItemDto) -> Unit = {}
) : ClipboardApplier {
    private val log = LoggerFactory.getLogger(ClipboardWatcher::class.java)

    private val spool: Path = dataDir.resolve("clipboard-spool")
    private val runtimeDir: Path = dataDir.resolve("clipboard-out")
    private val applied = LinkedHashMap<String, Long>()
    private val backend: Backend

    private var captureJob: Job? = null
    private var consumeJob: Job? = null
    private var watchProcess: Process? = null
    private var lastX11Hash = ""

    init {
        val wayland = !System.getenv("WAYLAND_DISPLAY").isNullOrBlank()
        val x11 = !System.getenv("DISPLAY").isNullOrBlank()
        backend = when {
            wayland && hasTool("wl-paste") && hasTool("wl-copy") -> Backend.WAYLAND
            x11 && hasTool("xclip") -> Backend.X11
            else -> Backend.NONE
        }
    }

    val available: Boolean get() = backend != Backend.NONE

    fun start() {
        if (!config.clipboardEnabled) {
            log.info("clipboard sync disabled by configuration")
            return
        }
        if (backend == Backend.NONE) {
            log.info("clipboard sync inert: no display, or wl-clipboard/xclip missing")
            return
        }
        Files.createDirectories(spool)
        Files.createDirectories(runtimeDir)
        log.info("clipboard sync via {}", backend)

        captureJob = scope.launch(Dispatchers.IO) {
            when (backend) {
                Backend.WAYLAND -> watchWayland()
                Backend.X11 -> pollX11()
                Backend.NONE -> Unit
            }
        }
        consumeJob = scope.launch(Dispatchers.IO) {
            consumeSpool()
        }
    }

    fun stop() {
        captureJob?.cancel()
        consumeJob?.cancel()
        runCatching { watchProcess?.destroy() }
        watchProcess = null
    }

    /** Writes a remote item into the local clipboard and suppresses the echo. */
    override fun applyRemote(item: ClipboardItemDto): Boolean {
        if (backend == Backend.NONE) return false
        if (item.skipped) return false
        val mime = item.mimeType.ifBlank { defaultMime(item.kind) }
        val payload = when (item.kind) {
            ClipboardService.KIND_TEXT -> item.text.toByteArray(Charsets.UTF_8)
            else -> {
                val file = item.blobId.takeIf { it.isNotBlank() }?.let { blobs.path(it) }
                if (file == null) {
                    log.debug("clipboard item {} lost its blob", item.itemId)
                    return false
                }
                when (item.kind) {
                    ClipboardService.KIND_FILES -> null // handled below (needs a path)
                    else -> Files.readAllBytes(file)
                }
            }
        }

        if (item.kind == ClipboardService.KIND_FILES) {
            if (!writeFilesClipboard(item)) return false
        } else {
            if (!writeClipboard(payload ?: return false, mime)) return false
        }

        val key = payload?.let { hash(it) } ?: item.blobId
        remember(key)
        log.debug("applied remote clipboard item {} ({})", item.itemId, item.kind)
        return true
    }

    // --- capture ------------------------------------------------------------

    private suspend fun watchWayland() {
        val script = spool.resolve("capture.sh")
        Files.writeString(
            script,
            """
            #!/bin/sh
            # Generated by atena-sync. $1 is the spool directory.
            dir="${'$'}1"
            mkdir -p "${'$'}dir"
            base="${'$'}dir/$(date +%s%N)-${'$'}${'$'}"
            cat > "${'$'}base.bin" || exit 0
            wl-paste --list-types 2>/dev/null > "${'$'}base.types" || true
            exit 0
            """.trimIndent()
        )
        script.toFile().setExecutable(true)

        while (scope.isActive) {
            try {
                val process = ProcessBuilder(
                    "wl-paste", "--watch", script.toString(), spool.toString()
                )
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start()
                watchProcess = process
                process.waitFor()
                log.debug("wl-paste --watch exited with {}", process.exitValue())
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (error: Throwable) {
                log.warn("wl-paste --watch failed: {}", error.message)
            }
            if (!scope.isActive) return
            delay(3_000)
        }
    }

    private suspend fun pollX11() {
        while (scope.isActive) {
            runCatching {
                val bytes = run("xclip", "-selection", "clipboard", "-o")
                if (bytes.isNotEmpty()) {
                    val sum = hash(bytes)
                    if (sum != lastX11Hash) {
                        lastX11Hash = sum
                        if (!isSuppressed(sum)) {
                            publishCaptured(bytes, listOf("text/plain"), "")
                        }
                    }
                }
            }.onFailure { log.debug("xclip poll failed: {}", it.message) }
            delay(700)
        }
    }

    private suspend fun consumeSpool() {
        while (scope.isActive) {
            runCatching { drainSpool() }
                .onFailure { log.debug("clipboard spool drain failed: {}", it.message) }
            delay(300)
        }
    }

    private fun drainSpool() {
        val files = Files.list(spool).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".bin") }
                .toList()
        }
        for (bin in files) {
            val meta = bin.resolveSibling(bin.fileName.toString().removeSuffix(".bin") + ".types")
            val types = if (Files.exists(meta)) runCatching {
                Files.readAllLines(meta).filter { it.isNotBlank() }.map { it.trim() }
            }.getOrDefault(emptyList()) else emptyList()
            val bytes = runCatching { Files.readAllBytes(bin) }.getOrNull()
            val original = originalName(bin, types)
            runCatching { Files.deleteIfExists(bin) }
            runCatching { Files.deleteIfExists(meta) }
            if (bytes == null || bytes.isEmpty()) continue
            val sum = hash(bytes)
            if (isSuppressed(sum)) continue
            publishCaptured(bytes, types, original)
        }
    }

    /** Turns a captured payload into a stored item and shares it with peers. */
    private fun publishCaptured(bytes: ByteArray, types: List<String>, originalName: String) {
        if (clipboard.isPaused()) return
        val lower = types.map { it.lowercase() }
        val kind = when {
            lower.any { it == "text/uri-list" } -> ClipboardService.KIND_FILES
            lower.any { it.startsWith("image/") } && !lower.any { it.startsWith("text/plain") } ->
                ClipboardService.KIND_IMAGE
            else -> ClipboardService.KIND_TEXT
        }
        val mime = when (kind) {
            ClipboardService.KIND_FILES -> "text/uri-list"
            ClipboardService.KIND_IMAGE -> lower.firstOrNull { it.startsWith("image/") } ?: "image/png"
            else -> lower.firstOrNull { it.startsWith("text/") } ?: "text/plain"
        }

        val tooBig = bytes.size.toLong() > config.clipboardMaxBytes
        val item = when {
            kind == ClipboardService.KIND_TEXT ->
                ClipboardItemDto(kind = kind, text = String(bytes, Charsets.UTF_8), mimeType = mime)
            tooBig ->
                ClipboardItemDto(
                    kind = kind,
                    fileName = originalName.ifBlank { guessName(mime) },
                    mimeType = mime,
                    sizeBytes = bytes.size.toLong(),
                    skipped = true
                )
            else -> {
                val id = blobs.put(bytes).getOrElse {
                    log.warn("could not store clipboard blob: {}", it.message)
                    return
                }
                ClipboardItemDto(
                    kind = kind,
                    blobId = id,
                    fileName = originalName.ifBlank { guessName(mime) },
                    mimeType = mime,
                    sizeBytes = bytes.size.toLong()
                )
            }
        }
        remember(hash(bytes))
        val response = clipboard.publish(item)
        if (response.stored) onLocalItem(response.item)
    }

    // --- write side ---------------------------------------------------------

    private fun writeClipboard(bytes: ByteArray, mime: String): Boolean {
        val command = when (backend) {
            Backend.WAYLAND -> listOf("wl-copy", "--type", mime)
            Backend.X11 -> listOf("xclip", "-selection", "clipboard", "-t", mime, "-i")
            Backend.NONE -> return false
        }
        return runCatching {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            process.outputStream.use { it.write(bytes) }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return false
            }
            process.exitValue() == 0
        }.getOrElse {
            log.warn("could not write the clipboard: {}", it.message)
            false
        }
    }

    /** A file copy arrives as a uri-list; the first readable file becomes a blob. */
    private fun writeFilesClipboard(item: ClipboardItemDto): Boolean {
        val file = item.blobId.takeIf { it.isNotBlank() }?.let { blobs.path(it) } ?: return false
        val target = runtimeDir.resolve(item.fileName.ifBlank { "atena-clipboard" })
        Files.createDirectories(runtimeDir)
        Files.copy(file, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val uri = target.toUri().toString()
        return writeClipboard(uri.toByteArray(Charsets.UTF_8), "text/uri-list")
    }

    // --- helpers ------------------------------------------------------------

    private fun remember(hash: String) {
        applied[hash] = System.currentTimeMillis()
        val cutoff = System.currentTimeMillis() - SUPPRESS_MS
        applied.entries.removeIf { it.value < cutoff }
    }

    private fun isSuppressed(hash: String): Boolean {
        val seen = applied[hash] ?: return false
        if (System.currentTimeMillis() - seen > SUPPRESS_MS) {
            applied.remove(hash)
            return false
        }
        return true
    }

    private fun run(vararg command: String): ByteArray {
        val process = ProcessBuilder(*command).redirectErrorStream(false).start()
        val bytes = process.inputStream.readBytes()
        process.waitFor(3, TimeUnit.SECONDS)
        return bytes
    }

    private fun originalName(bin: Path, types: List<String>): String {
        if (types.none { it.equals("text/uri-list", ignoreCase = true) }) return ""
        val text = runCatching { Files.readString(bin) }.getOrNull().orEmpty()
        val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() } ?: return ""
        return runCatching {
            val uri = java.net.URI(first)
            Paths.get(uri).fileName?.toString().orEmpty()
        }.getOrDefault("")
    }

    private fun guessName(mime: String): String {
        val extension = when {
            mime.contains("png") -> "png"
            mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
            mime.contains("gif") -> "gif"
            mime.contains("webp") -> "webp"
            else -> "bin"
        }
        return "clipboard.$extension"
    }

    private fun defaultMime(kind: String): String = when (kind) {
        ClipboardService.KIND_IMAGE -> "image/png"
        ClipboardService.KIND_FILES -> "text/uri-list"
        else -> "text/plain"
    }

    private fun hasTool(name: String): Boolean =
        System.getenv("PATH").orEmpty().split(':').any { dir ->
            dir.isNotBlank() && Files.isExecutable(Paths.get(dir, name))
        }

    private fun hash(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private enum class Backend { WAYLAND, X11, NONE }

    companion object {
        /** A same-machine echo arrives within milliseconds; 10s is generous. */
        const val SUPPRESS_MS = 10_000L
    }
}
