package me.rerere.rikkahub.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R

private const val TAG = "FloatingBallRecordingFgs"

/** Keeps microphone capture eligible while the floating ball is used over another app. */
class FloatingBallRecordingForegroundService : Service() {
    companion object {
        private const val ACTION_START = "me.rerere.rikkahub.action.FLOATING_BALL_RECORDING_START"
        private const val ACTION_STOP = "me.rerere.rikkahub.action.FLOATING_BALL_RECORDING_STOP"
        private var cleanup: (() -> Unit)? = null

        fun setCleanup(callback: (() -> Unit)?) {
            cleanup = callback
        }

        fun acquire(context: Context): Boolean = runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, FloatingBallRecordingForegroundService::class.java).setAction(ACTION_START),
            )
            true
        }.onFailure { Log.e(TAG, "Unable to start microphone foreground service", it) }
            .getOrDefault(false)

        fun release(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, FloatingBallRecordingForegroundService::class.java).setAction(ACTION_STOP),
                )
            }.onFailure { Log.e(TAG, "Unable to stop microphone foreground service", it) }
        }
    }

    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopService()
        } else {
            startForegroundSafely(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanup?.invoke()
        stopService()
        super.onDestroy()
    }

    private fun startForegroundSafely(startId: Int) {
        try {
            val notification = NotificationCompat.Builder(this, CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_rikkahub)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.floating_ball_recording))
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    2003,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(2003, notification)
            }
            foreground = true
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to enter microphone foreground mode", error)
            stopSelf(startId)
        }
    }

    private fun stopService() {
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        stopSelf()
    }
}
