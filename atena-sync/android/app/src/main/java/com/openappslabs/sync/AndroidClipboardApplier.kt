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

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Puts an item that arrived from the PC into the Android clipboard.
 *
 * Text is trivial. Binaries are copied to the app cache and shared as a
 * `content://` URI through [FileProvider], because a `file://` URI in a
 * ClipData throws on API 24+. Pasting another app then grants it read access.
 *
 * Notifications are sent from a background service, so on Android 13+ they
 * silently vanish until the user grants POST_NOTIFICATIONS; the clip itself
 * still lands.
 */
class AndroidClipboardApplier(
    private val context: Context,
    private val blobs: BlobStore
) : ClipboardApplier {

    override fun applyRemote(item: ClipboardItemDto): Boolean {
        if (item.skipped) return false
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        val clip = runCatching {
            when (item.kind) {
                ClipboardService.KIND_TEXT -> ClipData.newPlainText("Atena", item.text)
                else -> {
                    val file = item.blobId.takeIf { it.isNotBlank() }?.let { blobs.path(it) }
                        ?: return false
                    val copy = stage(file, item.fileName)
                    val uri = FileProvider.getUriForFile(
                        context, "${context.packageName}.fileprovider", copy
                    )
                    ClipData.newUri(context.contentResolver, item.fileName.ifBlank { "Atena" }, uri)
                }
            }
        }.getOrElse {
            Log.w(TAG, "could not build clipboard item ${item.itemId}: ${it.message}")
            return false
        }
        runCatching { manager.setPrimaryClip(clip) }.onFailure {
            Log.w(TAG, "setPrimaryClip refused: ${it.message}")
            return false
        }
        notify(item)
        return true
    }

    /** Cache copy keeps the original blob addressable by the GC. */
    private fun stage(source: java.nio.file.Path, name: String): java.io.File {
        val dir = java.io.File(context.cacheDir, "atena-clip").apply { mkdirs() }
        val target = java.io.File(dir, name.ifBlank { "atena-clipboard" })
        Files.copy(source, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return target
    }

    private fun notify(item: ClipboardItemDto) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Clipboard", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val preview = when (item.kind) {
                ClipboardService.KIND_TEXT -> item.text.take(120)
                ClipboardService.KIND_IMAGE -> "imagem copiada"
                else -> item.fileName.ifBlank { "arquivo copiado" }
            }
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setContentTitle("Copiado do ${item.originName.ifBlank { "PC" }}")
                .setContentText(preview)
                .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            manager.notify(CLIP_NOTIFICATION_ID, notification)
        }.onFailure { Log.d(TAG, "clipboard notification skipped: ${it.message}") }
    }

    companion object {
        private const val TAG = "AtenaClipboard"
        private const val CHANNEL = "atena_clipboard"
        private const val CLIP_NOTIFICATION_ID = 4711
    }
}
