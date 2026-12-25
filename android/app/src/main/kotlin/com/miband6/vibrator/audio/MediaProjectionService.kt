package com.miband6.vibrator.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.miband6.vibrator.MainActivity
import com.miband6.vibrator.R

/**
 * 持有 MediaProjection 的前台服务：
 * Android 10+ 要求先以 mediaProjection 类型进入前台，再调用 getMediaProjection；
 * Android 14+ 还要求声明 FOREGROUND_SERVICE_MEDIA_PROJECTION 权限。
 */
class MediaProjectionService : Service() {

    private var projection: MediaProjection? = null
    private var engine: AudioCaptureEngine? = null
    private var projectionCallback: MediaProjection.Callback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCapture(intent)
            ACTION_STOP -> stopCaptureAndSelf()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(intent: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            AudioReactiveBus.errors.tryEmit("Android 10 以下不支持系统音频捕获")
            stopSelf()
            return
        }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (data == null) {
            AudioReactiveBus.errors.tryEmit("缺少系统音频捕获授权数据")
            stopSelf()
            return
        }
        try {
            startForegroundCompat()
            stopCaptureInternal()
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = manager.getMediaProjection(resultCode, data)
            if (mp == null) {
                AudioReactiveBus.errors.tryEmit("获取系统音频捕获授权失败，请重试")
                stopCaptureAndSelf()
                return
            }
            projection = mp
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projection === mp) {
                        stopCaptureInternal()
                        AudioReactiveBus.errors.tryEmit("系统音频捕获已被停止")
                        stopForegroundCompat()
                        stopSelf()
                    }
                }
            }
            projectionCallback = cb
            mp.registerCallback(cb, null)
            val eng = AudioCaptureEngine(mp) { update ->
                AudioReactiveBus.updates.trySend(update)
            }
            engine = eng
            eng.start()
        } catch (e: Exception) {
            AudioReactiveBus.errors.tryEmit(
                "启动系统音频捕获失败: ${e.message ?: e.javaClass.simpleName}"
            )
            stopCaptureAndSelf()
        }
    }

    private fun startForegroundCompat() {
        ensureChannel()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_audio)
            .setContentTitle("音频律动运行中")
            .setContentText("正在跟随手机播放的声音驱动手环震动")
            .setContentIntent(pending)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "音频律动",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "系统音频捕获运行时的常驻通知"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun stopCaptureInternal() {
        try {
            engine?.stop()
        } catch (_: Exception) {
        }
        engine = null
        val mp = projection
        projection = null
        val cb = projectionCallback
        projectionCallback = null
        if (mp != null) {
            if (cb != null) {
                try {
                    mp.unregisterCallback(cb)
                } catch (_: Exception) {
                }
            }
            try {
                mp.stop()
            } catch (_: Exception) {
            }
        }
        AudioReactiveBus.updates.trySend(AudioUpdate(level = 0f))
    }

    private fun stopForegroundCompat() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
    }

    private fun stopCaptureAndSelf() {
        stopCaptureInternal()
        stopForegroundCompat()
        stopSelf()
    }

    override fun onDestroy() {
        stopCaptureInternal()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.miband6.vibrator.action.START_AUDIO_CAPTURE"
        const val ACTION_STOP = "com.miband6.vibrator.action.STOP_AUDIO_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val CHANNEL_ID = "audio_reactive"
        private const val NOTIFICATION_ID = 1001
    }
}
