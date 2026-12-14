/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.security

import com.openappslabs.atena.security.FileBackedKeyProtector
import com.openappslabs.atena.security.KeyProtector
import java.nio.file.Path

/**
 * Desktop/JVM storage-key protector. The wrapping key lives in a 0600 file
 * inside the security directory; platforms with a system keyring can provide
 * another [KeyProtector] through [SecurityOptions.protector].
 */
class JvmKeyProtector(securityDirectory: Path) : KeyProtector {
    private val delegate = FileBackedKeyProtector(securityDirectory.resolve("key-protector.key"))

    override val name: String = delegate.name

    override fun wrap(plaintext: ByteArray): ByteArray = delegate.wrap(plaintext)

    override fun unwrap(wrapped: ByteArray): ByteArray = delegate.unwrap(wrapped)
}
