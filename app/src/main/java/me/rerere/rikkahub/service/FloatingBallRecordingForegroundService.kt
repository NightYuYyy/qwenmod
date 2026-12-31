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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import java.util.UUID

private const val TAG = "FloatingBallRecordingFgs"
private const val START_HANDSHAKE_TIMEOUT_MILLIS = 3_000L

/** Coordinates the asynchronous startForeground callback with the recording admission path. */
internal class FloatingBallForegroundStartHandshake {
    private val pending = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    fun register(token: String): CompletableDeferred<Boolean> =
        CompletableDeferred<Boolean>().also { pending[token] = it }

    fun complete(token: String?, enteredForeground: Boolean) {
        if (token != null) pending.remove(token)?.complete(enteredForeground)
    }

    fun remove(token: String) {
        pending.remove(token)
    }
}

internal const val FLOATING_BALL_RECORDING_NOTIFICATION_ID = 2004

/** Keeps microphone capture eligible while the floating ball is used over another app. */
class FloatingBallRecordingForegroundService : Service() {
    companion object {
        private const val ACTION_START = "me.rerere.rikkahub.action.FLOATING_BALL_RECORDING_START"
        private const val ACTION_STOP = "me.rerere.rikkahub.action.FLOATING_BALL_RECORDING_STOP"
        private const val EXTRA_START_TOKEN = "start_token"
        private val startHandshake = FloatingBallForegroundStartHandshake()

        const val NOTIFICATION_ID = FLOATING_BALL_RECORDING_NOTIFICATION_ID
        private var cleanup: (() -> Unit)? = null

        fun setCleanup(callback: (() -> Unit)?) {
            cleanup = callback
        }

        suspend fun acquire(context: Context): Boolean {
            val token = UUID.randomUUID().toString()
            val result = startHandshake.register(token)
            return try {
                runCatching {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, FloatingBallRecordingForegroundService::class.java)
                            .setAction(ACTION_START)
                            .putExtra(EXTRA_START_TOKEN, token),
                    )
                }.onFailure {
                    Log.e(TAG, "Unable to start microphone foreground service", it)
                    startHandshake.complete(token, false)
                }
                val enteredForeground = withTimeoutOrNull(START_HANDSHAKE_TIMEOUT_MILLIS) { result.await() }
                if (enteredForeground == null) {
                    // A late service callback must not leave an orphaned foreground notification.
                    release(context)
                    false
                } else {
                    enteredForeground
                }
            } finally {
                startHandshake.remove(token)
            }
        }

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
            val enteredForeground = startForegroundSafely(startId)
            startHandshake.complete(intent?.getStringExtra(EXTRA_START_TOKEN), enteredForeground)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanup?.invoke()
        stopService()
        super.onDestroy()
    }

    private fun startForegroundSafely(startId: Int): Boolean {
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
                    FLOATING_BALL_RECORDING_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(FLOATING_BALL_RECORDING_NOTIFICATION_ID, notification)
            }
            foreground = true
            return true
        } catch (error: Throwable) {
            Log.e(TAG, "Unable to enter microphone foreground mode", error)
            stopSelf(startId)
            return false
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
