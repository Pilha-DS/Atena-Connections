/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 *
 * Atena SDK is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Atena SDK is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Atena SDK.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.atena.sdk

import java.security.MessageDigest

/**
 * The Atena Protocol v1 identifiers (see `PROTOCOL.md` at the repo root).
 *
 * Public on purpose: the hub, the daemon and every app embed the same values,
 * so a stream name means exactly the same thing whichever method carries it.
 */
object Identifiers {

    private val APP_ID = Regex("[a-z][a-z0-9]*(\\.[a-z0-9][a-z0-9_-]*)+")
    private val ATENA_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val CONTRACT = Regex("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+@[0-9]+")

    /** Reverse-DNS style: `com.openappslabs.jotter`. */
    fun appId(value: String): Boolean = value.length in 3..128 && value.matches(APP_ID)

    /** Opaque, app-chosen: `atena_adwnd2qoi21n1902e0o2iqdan992e3`. */
    fun atenaId(value: String): Boolean = value.length in 1..128 && value.matches(ATENA_ID)

    /** `app_id/contract@N`, so a reader can tell whose format it is. */
    fun contract(value: String): Boolean = value.length <= 160 && value.matches(CONTRACT)

    fun blobName(value: String): Boolean =
        value.length in 1..128 && value.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
}

/** Lowercase hex SHA-256. */
fun sha256Hex(value: String): String = sha256Hex(value.toByteArray(Charsets.UTF_8))

fun sha256Hex(value: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }

/**
 * The convergence rule, in one place: last write wins on the app clock, ties
 * broken by the device id (lexicographic, higher wins). Two replicas that apply
 * the same rule reach the same winner without coordinating, so a pull/push loop
 * cannot ping-pong.
 *
 * The clock is the **app's write clock**, never the sync clock. That is the
 * whole anti-loop contract: a pull copies the winner's clock, and a sync pass
 * never invents a new one.
 */
fun streamWins(
    incomingUpdated: Long,
    incomingOrigin: String,
    storedUpdated: Long,
    storedOrigin: String
): Boolean = when {
    incomingUpdated > storedUpdated -> true
    incomingUpdated < storedUpdated -> false
    else -> incomingOrigin.isNotEmpty() && incomingOrigin > storedOrigin
}
