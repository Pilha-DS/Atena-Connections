/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk

import com.openappslabs.atena.sdk.integrity.BlockManifest
import com.openappslabs.atena.sdk.integrity.RustBlockManifest
import com.openappslabs.atena.sdk.integrity.RustProtocol
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlockManifestInteropTest {
    @Test
    fun `manifest matches the shared vector and round-trips JSON`() {
        val file = Files.createTempFile("atena-manifest-", ".bin")
        try {
            Files.write(file, "abc".toByteArray())
            val manifest = RustBlockManifest.build(file, 2)
            assertEquals("atena-block-manifest-v1", manifest.format)
            assertEquals(1, manifest.version)
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", manifest.sha256)
            assertEquals(3, manifest.size)
            assertEquals(2, manifest.blockCount)
            assertEquals(2, manifest.blocks.size)

            val json = RustBlockManifest.toJson(manifest)
            assertEquals(manifest, RustBlockManifest.fromJson(json))
            assertTrue(RustBlockManifest.verify(file, manifest))
            assertTrue(RustBlockManifest.verifyJson(file, json))
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `protocol identifiers delegate to the Rust contract`() {
        assertTrue(RustProtocol.appId("com.openappslabs.jotter"))
        assertFalse(RustProtocol.appId("a"))
        assertTrue(RustProtocol.atenaId("atena_adwnd2qoi21n1902e0o2iqdan992e3"))
        assertTrue(RustProtocol.contract("com.openappslabs.jotter/data@1"))
        assertTrue(RustProtocol.blobName("file.txt"))
    }

    @Test
    fun `block manifest type stays internal`() {
        val manifest = BlockManifest(
            format = "atena-block-manifest-v1",
            version = 1,
            sha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            size = 0,
            blockSize = 1_048_576,
            blockCount = 0,
            blocks = emptyList()
        )
        assertEquals(manifest, RustBlockManifest.fromJson(RustBlockManifest.toJson(manifest)))
    }
}
