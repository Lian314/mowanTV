// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.session.MediaSession
import android.os.Build
import android.os.IBinder

internal object BackgroundPlaybackBridge {
    @Volatile var token: MediaSession.Token? = null
    @Volatile var seriesTitle: String = "魔丸短剧"
    @Volatile var episodeLabel: String = "后台声音播放"
    @Volatile var isPlaying: Boolean = false
    @Volatile var canPrev: Boolean = false
    @Volatile var canNext: Boolean = false
    @Volatile var artwork: Bitmap? = null
    @Volatile var onTogglePlay: (() -> Unit)? = null
    @Volatile var onPrevEpisode: (() -> Unit)? = null
    @Volatile var onNextEpisode: (() -> Unit)? = null
    @Volatile var onStopBackground: (() -> Unit)? = null
}

/**
 * Keeps ExoPlayer audio alive and exposes lock-screen / notification-shade media controls
 * while the user navigates away from the player in background listening mode.
 */
class BackgroundPlaybackService : Service() {
    companion object {
        private const val CHANNEL_ID = "mowan_background_audio"
        private const val NOTIFICATION_ID = 1637
        const val ACTION_START_OR_UPDATE = "com.mowanduanju.mobile.action.BG_AUDIO_UPDATE"
        const val ACTION_TOGGLE = "com.mowanduanju.mobile.action.BG_AUDIO_TOGGLE"
        const val ACTION_PREV = "com.mowanduanju.mobile.action.BG_AUDIO_PREV"
        const val ACTION_NEXT = "com.mowanduanju.mobile.action.BG_AUDIO_NEXT"
        const val ACTION_STOP = "com.mowanduanju.mobile.action.BG_AUDIO_STOP"

        fun sync(context: Context): Boolean {
            val intent =
                Intent(context, BackgroundPlaybackService::class.java).apply {
                    action = ACTION_START_OR_UPDATE
                }
            return try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (_: Throwable) {
                false
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, BackgroundPlaybackService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val action = intent?.action ?: ACTION_START_OR_UPDATE
        when (action) {
            ACTION_TOGGLE -> BackgroundPlaybackBridge.onTogglePlay?.invoke()
            ACTION_PREV -> BackgroundPlaybackBridge.onPrevEpisode?.invoke()
            ACTION_NEXT -> BackgroundPlaybackBridge.onNextEpisode?.invoke()
            ACTION_STOP -> {
                BackgroundPlaybackBridge.onStopBackground?.invoke()
                stopSelfCleanly()
                return START_NOT_STICKY
            }
        }
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Throwable) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        BackgroundPlaybackBridge.onStopBackground?.invoke()
        stopSelfCleanly()
        super.onTaskRemoved(rootIntent)
    }

    private fun stopSelfCleanly() {
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(CHANNEL_ID, "后台听剧播放", NotificationManager.IMPORTANCE_LOW).apply {
                description = "后台播放短剧声音与锁屏控制"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent =
            Intent(this, MainActivity::class.java).apply {
                flags =
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        val piFlags =
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val openPi = PendingIntent.getActivity(this, 100, openIntent, piFlags)

        fun servicePi(action: String, code: Int): PendingIntent =
            PendingIntent.getService(
                this,
                code,
                Intent(this, BackgroundPlaybackService::class.java).setAction(action),
                piFlags,
            )

        val playing = BackgroundPlaybackBridge.isPlaying
        val statusText =
            buildString {
                append(BackgroundPlaybackBridge.episodeLabel.ifBlank { "第 1 集" })
                append(if (playing) " · 后台播放中" else " · 已暂停")
            }
        val builder =
            if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
        builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(BackgroundPlaybackBridge.seriesTitle.ifBlank { "魔丸短剧" })
            .setContentText(statusText)
            .setSubText("后台听剧")
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setContentIntent(openPi)
            .setDeleteIntent(servicePi(ACTION_STOP, 104))

        BackgroundPlaybackBridge.artwork?.takeIf { !it.isRecycled }?.let { builder.setLargeIcon(it) }

        @Suppress("DEPRECATION")
        builder.addAction(
            android.R.drawable.ic_media_previous,
            "上一集",
            servicePi(ACTION_PREV, 101),
        )
        @Suppress("DEPRECATION")
        builder.addAction(
            if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            if (playing) "暂停" else "播放",
            servicePi(ACTION_TOGGLE, 102),
        )
        @Suppress("DEPRECATION")
        builder.addAction(
            android.R.drawable.ic_media_next,
            "下一集",
            servicePi(ACTION_NEXT, 103),
        )
        @Suppress("DEPRECATION")
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            "关闭",
            servicePi(ACTION_STOP, 104),
        )

        val mediaStyle = Notification.MediaStyle()
        BackgroundPlaybackBridge.token?.let { mediaStyle.setMediaSession(it) }
        mediaStyle.setShowActionsInCompactView(0, 1, 2)
        builder.setStyle(mediaStyle)
        return builder.build()
    }
}
