/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.integrity

import com.openappslabs.atena.core.generated.AtenaCoreException
import com.openappslabs.atena.core.generated.BlockDescriptor as GeneratedBlockDescriptor
import com.openappslabs.atena.core.generated.BlockManifest as GeneratedBlockManifest
import com.openappslabs.atena.core.generated.blockManifestFromJson
import com.openappslabs.atena.core.generated.blockManifestToJson
import com.openappslabs.atena.core.generated.buildBlockManifest
import com.openappslabs.atena.core.generated.verifyFileBlockManifest
import com.openappslabs.atena.core.generated.verifyFileBlockManifestJson
import java.nio.file.Path

/** One block of a file manifest. */
data class BlockDescriptor(
    val index: Int,
    val offset: Long,
    val size: Long,
    val sha256: String
)

/** Versioned file manifest shared by transfer paths. */
data class BlockManifest(
    val format: String,
    val version: Int,
    val sha256: String,
    val size: Long,
    val blockSize: Long,
    val blockCount: Int,
    val blocks: List<BlockDescriptor>
)

/**
 * Internal adapter around the Rust block manifest. The public API exchanges
 * plain Kotlin values and paths; generated UniFFI types stay inside this file.
 */
internal object RustBlockManifest {
    fun defaultBlockSize(): Long = com.openappslabs.atena.core.generated.defaultBlockSize().toLong()

    fun build(path: Path, blockSize: Long = defaultBlockSize()): BlockManifest =
        translate("manifest build failed") {
            buildBlockManifest(path.toString(), blockSize.toULong()).toKotlin()
        }

    fun toJson(manifest: BlockManifest): String =
        translate("manifest JSON encoding failed") {
            blockManifestToJson(manifest.toGenerated())
        }

    fun fromJson(json: String): BlockManifest =
        translate("manifest JSON parsing failed") {
            blockManifestFromJson(json).toKotlin()
        }

    fun verify(path: Path, manifest: BlockManifest): Boolean =
        translate("manifest verification failed") {
            verifyFileBlockManifest(path.toString(), manifest.toGenerated())
        }

    fun verifyJson(path: Path, manifestJson: String): Boolean =
        translate("manifest verification failed") {
            verifyFileBlockManifestJson(path.toString(), manifestJson)
        }

    private inline fun <T> translate(message: String, block: () -> T): T = try {
        block()
    } catch (error: AtenaCoreException) {
        throw IllegalStateException(message, error)
    }

    private fun GeneratedBlockManifest.toKotlin(): BlockManifest = BlockManifest(
        format = format,
        version = version.toInt(),
        sha256 = sha256,
        size = size.toLong(),
        blockSize = blockSize.toLong(),
        blockCount = blockCount.toInt(),
        blocks = blocks.map { it.toKotlin() }
    )

    private fun GeneratedBlockDescriptor.toKotlin(): BlockDescriptor = BlockDescriptor(
        index = index.toInt(),
        offset = offset.toLong(),
        size = size.toLong(),
        sha256 = sha256
    )

    private fun BlockManifest.toGenerated(): GeneratedBlockManifest = GeneratedBlockManifest(
        format = format,
        version = version.toUInt(),
        sha256 = sha256,
        size = size.toULong(),
        blockSize = blockSize.toULong(),
        blockCount = blockCount.toUInt(),
        blocks = blocks.map { block ->
            GeneratedBlockDescriptor(
                index = block.index.toUInt(),
                offset = block.offset.toULong(),
                size = block.size.toULong(),
                sha256 = block.sha256
            )
        }
    )
}
