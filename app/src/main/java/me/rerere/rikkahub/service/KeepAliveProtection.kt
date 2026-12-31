package me.rerere.rikkahub.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log

private const val TAG_KEEP_ALIVE = "KeepAliveProtection"

enum class KeepAliveLocationAuthorization {
    MISSING_COARSE,
    NEEDS_BACKGROUND,
    SERVICES_OFF,
    READY,
}

object KeepAliveLocationAuth {
    fun hasCoarse(context: Context): Boolean = context.checkSelfPermission(
        Manifest.permission.ACCESS_COARSE_LOCATION,
    ) == PackageManager.PERMISSION_GRANTED

    fun hasBackground(context: Context): Boolean =
        hasCoarse(context) && (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            )

    fun isLocationEnabled(context: Context): Boolean {
        val manager = context.getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager.isLocationEnabled
        } else {
            manager.getProviders(true).any { it != LocationManager.PASSIVE_PROVIDER }
        }
    }

    fun state(context: Context): KeepAliveLocationAuthorization = when {
        !hasCoarse(context) -> KeepAliveLocationAuthorization.MISSING_COARSE
        !hasBackground(context) -> KeepAliveLocationAuthorization.NEEDS_BACKGROUND
        !isLocationEnabled(context) -> KeepAliveLocationAuthorization.SERVICES_OFF
        else -> KeepAliveLocationAuthorization.READY
    }
}

/** 静音 PCM 循环，仅用于用户主动开启的后台保活；不申请音频焦点、不录音。 */
internal class SilentKeepAliveAudio {
    private var audio: AudioTrack? = null
    val isPlaying: Boolean get() = audio?.playState == AudioTrack.PLAYSTATE_PLAYING

    fun start(): Boolean {
        if (audio != null) return true
        var candidate: AudioTrack? = null
        try {
            val rate = 16_000
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(rate * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            candidate = track
            val sample = ShortArray(rate)
            if (track.write(sample, 0, rate) != rate) {
                throw IllegalStateException("AudioTrack write returned short count")
            }
            if (track.setLoopPoints(0, rate, -1) != AudioTrack.SUCCESS) {
                throw IllegalStateException("AudioTrack setLoopPoints failed")
            }
            track.play()
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                throw IllegalStateException("AudioTrack did not enter PLAYING state")
            }
            audio = track
            return true
        } catch (t: Throwable) {
            Log.w(TAG_KEEP_ALIVE, "silent keep-alive audio start failed", t)
            try {
                candidate?.release()
            } catch (releaseError: Throwable) {
                Log.w(TAG_KEEP_ALIVE, "silent keep-alive audio cleanup failed", releaseError)
            }
            return false
        }
    }

    fun stop() {
        val track = audio
        audio = null
        if (track == null) return
        try {
            track.stop()
        } catch (t: Throwable) {
            Log.w(TAG_KEEP_ALIVE, "silent keep-alive audio stop failed", t)
        } finally {
            try {
                track.release()
            } catch (t: Throwable) {
                Log.w(TAG_KEEP_ALIVE, "silent keep-alive audio release failed", t)
            }
        }
    }
}

/**
 * 只订阅粗略位置用于保活，回调里丢弃坐标，不读取、不保存、不上传。
 * 主线程调用。
 */
internal class ApproximateKeepAliveLocation(
    private val app: Context,
    private val onProviderLost: () -> Unit,
) : LocationListener {
    private val locationManager by lazy { app.getSystemService(LocationManager::class.java) }
    private var provider: String? = null

    val isRegistered: Boolean get() = provider != null

    @SuppressLint("MissingPermission") // 调用前由 KeepAliveLocationAuth 检查粗略 + 后台定位授权
    fun start(): Boolean {
        if (isRegistered) return true
        val manager = locationManager ?: return false
        val providers = runCatching { manager.getProviders(true) }.getOrElse {
            Log.w(TAG_KEEP_ALIVE, "location providers read failed", it)
            return false
        }
        val selected = when {
            LocationManager.NETWORK_PROVIDER in providers -> LocationManager.NETWORK_PROVIDER
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                LocationManager.FUSED_PROVIDER in providers -> LocationManager.FUSED_PROVIDER
            else -> {
                Log.w(TAG_KEEP_ALIVE, "no coarse location provider available")
                return false
            }
        }
        return try {
            manager.requestLocationUpdates(selected, 60_000L, 0f, this, Looper.getMainLooper())
            provider = selected
            true
        } catch (t: Throwable) {
            Log.w(TAG_KEEP_ALIVE, "location keep-alive start failed provider=$selected", t)
            false
        }
    }

    fun stop() {
        val selected = provider ?: return
        provider = null
        try {
            locationManager?.removeUpdates(this)
        } catch (t: Throwable) {
            Log.w(TAG_KEEP_ALIVE, "location keep-alive stop failed provider=$selected", t)
        }
    }

    override fun onLocationChanged(location: Location) = Unit // 故意丢弃，不保存也不上传

    override fun onProviderDisabled(provider: String) {
        if (this.provider == provider) {
            stop()
            onProviderLost()
        }
    }

    @Deprecated("Required for Android 10 and earlier")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    override fun onProviderEnabled(provider: String) = Unit
}

/**
 * 持有聊天生成前台服务期间的可选保活资源：
 * 静音音频、粗略定位（二者默认关闭，仅本地任务切后台时生效）。
 */
internal class KeepAliveProtectionController(
    private val app: Context,
    private val onRefreshRequested: () -> Unit,
) {
    private val audio = SilentKeepAliveAudio()
    private val location = ApproximateKeepAliveLocation(app, onRefreshRequested)

    val isAudioActive: Boolean get() = audio.isPlaying
    val isLocationActive: Boolean get() = location.isRegistered

    fun wantsLocation(backgroundTaskActive: Boolean): Boolean =
        backgroundTaskActive &&
            KeepAlivePrefs.isLocationProtectionEnabled(app) &&
            KeepAliveLocationAuth.state(app) == KeepAliveLocationAuthorization.READY

    /**
     * @param backgroundTaskActive 本地任务正在运行且应用已不在前台
     * @param locationForegroundAllowed 前台服务已声明 location 类型，可以开始定位监听
     */
    fun refresh(backgroundTaskActive: Boolean, locationForegroundAllowed: Boolean) {
        val wantAudio = backgroundTaskActive && KeepAlivePrefs.isSilentAudioEnabled(app)
        if (wantAudio) {
            if (!audio.start() && !audio.isPlaying) {
                Log.w(TAG_KEEP_ALIVE, "audio protection requested but not active")
            }
        } else {
            audio.stop()
        }

        val wantLocation = wantsLocation(backgroundTaskActive) && locationForegroundAllowed
        if (wantLocation) {
            if (!location.start() && !location.isRegistered) {
                Log.w(TAG_KEEP_ALIVE, "location protection requested but not active")
            }
        } else {
            location.stop()
        }
    }

    fun stop() {
        audio.stop()
        location.stop()
    }
}
