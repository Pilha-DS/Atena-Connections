/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.store

import com.openappslabs.atena.sdk.sha256Hex
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * File-backed content-addressed blob store.
 *
 * Layout: `<root>/blobs/<sha256>`. Writes go to a temp file and are moved into
 * place atomically, so a crash never leaves a half blob behind.
 */
class FileBlobStore(
    root: Path,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES
) : BlobBytes {

    private val log = LoggerFactory.getLogger(FileBlobStore::class.java)
    val dir: Path = root.resolve("blobs")

    init {
        Files.createDirectories(dir)
    }

    override fun put(bytes: ByteArray, expectedHash: String): Result<String> = runCatching {
        val hash = sha256Hex(bytes)
        if (expectedHash.isNotBlank() && !expectedHash.equals(hash, ignoreCase = true)) {
            error("sha256 mismatch: announced $expectedHash, got $hash")
        }
        val target = dir.resolve(hash)
        if (!Files.exists(target)) {
            val tmp = Files.createTempFile(dir, "blob-", ".part")
            Files.write(tmp, bytes)
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        hash
    }

    override fun read(hash: String): ByteArray? {
        val file = file(hash) ?: return null
        return runCatching { Files.readAllBytes(file) }.getOrNull()
    }

    override fun exists(hash: String): Boolean = file(hash) != null

    override fun remove(hash: String) {
        val file = file(hash) ?: return
        runCatching { Files.deleteIfExists(file) }
            .onFailure { log.warn("could not remove blob {}: {}", hash, it.message) }
    }

    override fun size(hash: String): Long = file(hash)?.let { runCatching { Files.size(it) }.getOrDefault(0L) } ?: 0L

    override fun collect(referenced: Set<String>) {
        runCatching {
            val files = Files.list(dir).use { stream -> stream.toList() }
                .filter { Files.isRegularFile(it) }
                .map { it to Files.getLastModifiedTime(it).toMillis() }
                .sortedBy { it.second }
            var total = files.sumOf { runCatching { Files.size(it.first) }.getOrDefault(0L) }
            for ((file, _) in files) {
                if (total <= maxTotalBytes) break
                val hash = file.fileName.toString()
                if (hash in referenced) continue
                if (hash.endsWith(".part")) {
                    Files.deleteIfExists(file)
                    continue
                }
                val bytes = runCatching { Files.size(file) }.getOrDefault(0L)
                Files.deleteIfExists(file)
                total -= bytes
            }
        }.onFailure { log.warn("blob collection failed: {}", it.message) }
    }

    private fun file(hash: String): Path? {
        if (hash.length != 64 || hash.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
        val file = dir.resolve(hash.lowercase())
        return if (Files.isRegularFile(file)) file else null
    }

    companion object {
        const val DEFAULT_MAX_TOTAL_BYTES = 500L * 1024 * 1024
    }
}
