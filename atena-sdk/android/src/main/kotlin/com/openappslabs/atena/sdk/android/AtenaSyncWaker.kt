/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena SDK
 */

package com.openappslabs.atena.sdk.android

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

/**
 * Wakes the Atena Sync daemon that runs on this same device.
 *
 * The daemon app exposes an invisible Activity
 * (`com.openappslabs.sync.action.WAKE`) that starts its foreground service.
 * Android 10+ only lets an app with a visible window start an Activity, which
 * is exactly the situation where a sync round is triggered by the user
 * opening the app — the same nudge the Atena keyboard sends when it appears.
 *
 * The wait is for the daemon, not a retry of the caller's round: when the
 * daemon was dead the current round may still fail, and the caller's next
 * tick finds it up. A background round cannot start the Activity at all; that
 * case is answered by the daemon's own watchdog, not here.
 */
object AtenaSyncWaker {

    /** Loopback used by the daemon on this device. */
    const val LOOPBACK_URL = "http://127.0.0.1:18765"

    private const val TAG = "AtenaSyncWaker"
    private const val SYNC_PACKAGE = "com.openappslabs.atena.sync"
    private const val WAKE_ACTION = "com.openappslabs.sync.action.WAKE"

    /** One wake per this window, so a fast sync loop cannot spam the app. */
    private const val WAKE_COOLDOWN_MS = 10_000L

    /** How long to wait for the daemon to answer after being asked to start. */
    private const val READY_TIMEOUT_MS = 2_500L

    /** Grace for a caller that is inside the cooldown of the one that woke it. */
    private const val COOLDOWN_GRACE_MS = 600L

    private const val HEALTH_TIMEOUT_MS = 700

    /** A missing daemon must not cost the full wait on every round. */
    private const val MISSING_RETRY_MS = 10 * 60 * 1000L

    private val lastWakeAt = AtomicLong(0L)
    private val missingUntil = AtomicLong(0L)

    /** True when [baseUrl] is the daemon on this device (not a remote hub). */
    fun isLoopback(baseUrl: String): Boolean {
        if (baseUrl.isBlank()) return true
        val host = baseUrl.trim()
            .removePrefix("http://").removePrefix("https://")
            .substringBefore('/').substringBefore(':').lowercase()
        return host == "127.0.0.1" || host == "localhost" || host == "::1"
    }

    /**
     * Makes sure the daemon answers before a sync round. Safe to call on every
     * round: when it is already up this is one cheap request on loopback.
     *
     * Returns true when the daemon is reachable, false when it is not (or when
     * it belongs to another machine, which this cannot wake).
     */
    suspend fun ensureRunning(context: Context, baseUrl: String = LOOPBACK_URL): Boolean =
        withContext(Dispatchers.IO) { ensureRunningBlocking(context, baseUrl) }

    /** Blocking variant for workers; never call it from the main thread. */
    fun ensureRunningBlocking(context: Context, baseUrl: String = LOOPBACK_URL): Boolean {
        if (!isLoopback(baseUrl)) return true
        val base = baseUrl.trim().ifBlank { LOOPBACK_URL }.trimEnd('/')
        if (healthOk(base)) return true
        if (System.currentTimeMillis() < missingUntil.get()) return false
        // A background round cannot start an Activity at all, so waiting for a
        // daemon it cannot wake would only delay the round: report it down and
        // let the next foreground round (or the daemon's watchdog) fix it.
        if (!hasVisibleWindow()) return false

        val claimed = claimWakeSlot()
        if (claimed && !startWakeActivity(context)) return false

        // The caller that just woke the daemon waits the full boot; a caller
        // inside the cooldown only gives it a short grace, because the first
        // one is already waiting for the same daemon.
        val timeout = if (claimed) READY_TIMEOUT_MS else COOLDOWN_GRACE_MS
        val deadline = System.currentTimeMillis() + timeout
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(200L)
            if (healthOk(base)) return true
        }
        return false
    }

    /** True when this caller is the one that may start the daemon now. */
    private fun claimWakeSlot(): Boolean {
        val now = System.currentTimeMillis()
        while (true) {
            val previous = lastWakeAt.get()
            if (now - previous < WAKE_COOLDOWN_MS) return false
            if (lastWakeAt.compareAndSet(previous, now)) return true
        }
    }

    /**
     * `false` means the daemon app is not installed, so the next ten minutes
     * skip the attempt instead of blocking the round again.
     */
    private fun startWakeActivity(context: Context): Boolean {
        val intent = Intent(WAKE_ACTION).apply {
            setPackage(SYNC_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        }
        return try {
            context.startActivity(intent)
            Log.i(TAG, "asked Atena Sync to start")
            true
        } catch (missing: ActivityNotFoundException) {
            Log.d(TAG, "Atena Sync is not installed: ${missing.message}")
            missingUntil.set(System.currentTimeMillis() + MISSING_RETRY_MS)
            false
        } catch (refused: Throwable) {
            // Background activity start blocked: the window is not visible.
            Log.d(TAG, "wake refused: ${refused.message}")
            false
        }
    }

    /**
     * Android 10+ only lets an app with a visible window start an Activity.
     * Checking it first turns a silent refusal into an immediate "down" answer.
     */
    private fun hasVisibleWindow(): Boolean {
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        return state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    private fun healthOk(base: String): Boolean = runCatching {
        val connection = (URL("$base/health").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = HEALTH_TIMEOUT_MS
            readTimeout = HEALTH_TIMEOUT_MS
        }
        try {
            connection.responseCode in 200..299
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)
}
