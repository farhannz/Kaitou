package com.farhannz.kaitou.helpers

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

object NotificationHelper {

    const val OVERLAY_CHANNEL_ID = "overlay_service_channel"
    const val CAPTURE_CHANNEL_ID = "capture_service_channel"
    const val OVERLAY_NOTIFICATION_ID = 1770
    const val CAPTURE_NOTIFICATION_ID = 1991

    /**
     * Channel left behind by builds that created it inline in ScreenshotServiceRework.
     * Notification channels are never removed automatically, so delete it explicitly to
     * keep Settings › Apps › Notifications showing a single "Screen Capture" row.
     */
    private const val LEGACY_CAPTURE_CHANNEL_ID = "ScreenshotRework"

    fun createNotificationChannels(context: Context) {
        val overlayChannel = NotificationChannel(
            OVERLAY_CHANNEL_ID,
            "Overlay Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows floating button"
        }

        val captureChannel = NotificationChannel(
            CAPTURE_CHANNEL_ID,
            "Screen Capture",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Handles screen captures"
        }

        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(overlayChannel)
        manager.createNotificationChannel(captureChannel)
        // No-op when the channel does not exist; safe to call on every service start.
        manager.deleteNotificationChannel(LEGACY_CAPTURE_CHANNEL_ID)
    }
}