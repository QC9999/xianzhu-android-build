package com.app.pakeplus

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 后台播放前台服务：
 *  - 播放时显示常驻通知（上一首 / 暂停 / 下一首 / 停止），不用切回 App 就能控制
 *  - startForeground 让 WebView 进程保持前台优先级，避免切后台/黑屏后被休眠、卡顿或定时器停掉
 *  - 持有 PARTIAL_WAKE_LOCK，黑屏后 JS 的 ended 事件仍能触发自动播放下一首
 */
class PlaybackService : Service() {

    companion object {
        const val ACTION_UPDATE = "com.qc9999.xianzhu.action.PLAYBACK_UPDATE"
        const val ACTION_BUTTON = "com.qc9999.xianzhu.action.PLAYBACK_BUTTON"
        const val ACTION_CONTROL = "com.qc9999.xianzhu.MEDIA_CONTROL"
        const val EXTRA_PLAYING = "playing"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ARTIST = "artist"
        const val EXTRA_DURATION = "duration"
        const val EXTRA_POSITION = "position"
        const val EXTRA_CAN_PREV = "can_prev"
        const val EXTRA_CAN_NEXT = "can_next"
        const val EXTRA_CMD = "cmd"
        const val CHANNEL_ID = "xianzhu_playback_controls"
        const val NOTIFICATION_ID = 20261
    }

    private var mediaSession: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var isPlaying: Boolean = false
    private var title: String = "弦柱"
    private var artist: String = ""
    private var durationMs: Long = 0L
    private var positionMs: Long = 0L
    private var canPrev: Boolean = false
    private var canNext: Boolean = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        initMediaSession()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID, "弦柱播放控制", NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "显示正在播放的歌曲，并提供播放/暂停、上一首、下一首、停止控制"
            channel.setShowBadge(false)
            channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            manager.createNotificationChannel(channel)
        }
    }

    private fun initMediaSession() {
        try {
            mediaSession = MediaSession(this, "XianzhuPlayback").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() { sendControl("toggle") }
                    override fun onPause() { sendControl("pause") }
                    override fun onStop() { sendControl("stop") }
                    override fun onSkipToNext() { sendControl("next") }
                    override fun onSkipToPrevious() { sendControl("prev") }
                })
                isActive = true
            }
        } catch (e: Exception) {
            mediaSession = null
        }
    }

    private fun sendControl(cmd: String) {
        try {
            val i = Intent(ACTION_CONTROL).setPackage(packageName).putExtra(EXTRA_CMD, cmd)
            sendBroadcast(i)
        } catch (e: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_UPDATE -> handleUpdate(intent)
            ACTION_BUTTON -> {
                val cmd = intent.getStringExtra(EXTRA_CMD) ?: ""
                if (cmd.isNotEmpty()) {
                    sendControl(cmd)
                    if (cmd == "stop") {
                        // 不依赖 JS 回复，停止按钮也立即撤下通知并释放前台服务
                        releaseWakeLock()
                        updateSession(false)
                        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) {}
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleUpdate(intent: Intent) {
        isPlaying = intent.getBooleanExtra(EXTRA_PLAYING, false)
        title = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "弦柱"
        artist = intent.getStringExtra(EXTRA_ARTIST) ?: ""
        durationMs = intent.getLongExtra(EXTRA_DURATION, 0L)
        positionMs = intent.getLongExtra(EXTRA_POSITION, 0L)
        canPrev = intent.getBooleanExtra(EXTRA_CAN_PREV, false)
        canNext = intent.getBooleanExtra(EXTRA_CAN_NEXT, false)
        updateSession(isPlaying)
        if (isPlaying) {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            acquireWakeLock()
        } else {
            releaseWakeLock()
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) {}
            stopSelf()
        }
    }

    private fun updateSession(playing: Boolean) {
        val session = mediaSession ?: return
        try {
            val metadata = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                .build()
            session.setMetadata(metadata)
            val state = PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .setState(
                    if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    positionMs,
                    if (playing) 1f else 0f
                )
                .build()
            session.setPlaybackState(state)
            session.isActive = true
        } catch (e: Exception) {
        }
    }

    private fun buttonIntent(cmd: String, requestCode: Int): PendingIntent {
        val i = Intent(this, PlaybackService::class.java)
            .setAction(ACTION_BUTTON)
            .putExtra(EXTRA_CMD, cmd)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(this, requestCode, i, flags)
    }

    private fun buildNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this, 100, launchIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(if (artist.isNotBlank()) "$artist · 正在播放" else "正在播放")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .addAction(android.R.drawable.ic_media_previous, "上一首", buttonIntent("prev", 101))
            .addAction(
                if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (isPlaying) "暂停" else "播放", buttonIntent("toggle", 102)
            )
            .addAction(android.R.drawable.ic_media_next, "下一首", buttonIntent("next", 103))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", buttonIntent("stop", 104))
        return builder.build()
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Xianzhu:PlaybackWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(6 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        try { mediaSession?.isActive = false; mediaSession?.release() } catch (e: Exception) {}
        mediaSession = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
