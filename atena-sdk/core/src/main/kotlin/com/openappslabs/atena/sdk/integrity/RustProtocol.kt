/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.integrity

import com.openappslabs.atena.core.generated.isValidAppId
import com.openappslabs.atena.core.generated.isValidAtenaId
import com.openappslabs.atena.core.generated.isValidBlobName
import com.openappslabs.atena.core.generated.isValidContract

/** Internal adapter for the Atena Protocol v1 identifiers implemented in Rust. */
internal object RustProtocol {
    fun appId(value: String): Boolean = isValidAppId(value)

    fun atenaId(value: String): Boolean = isValidAtenaId(value)

    fun contract(value: String): Boolean = isValidContract(value)

    fun blobName(value: String): Boolean = isValidBlobName(value)
}
