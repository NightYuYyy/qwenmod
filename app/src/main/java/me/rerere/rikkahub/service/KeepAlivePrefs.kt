package me.rerere.rikkahub.service

import android.content.Context

/**
 * 后台保活增强的用户选择，全部默认保守：
 * - 静音音频 / 粗略定位保活默认关闭，仅在本地任务切后台时短暂启用；
 * - 无障碍自动补回默认开启，但只在用户曾经开过 Phone Use 且已有 Shizuku 授权时补自己的条目。
 */
object KeepAlivePrefs {
    private const val PREFS = "background_keep_alive_enhancements"
    private const val KEY_SILENT_AUDIO = "silent_audio"
    private const val KEY_LOCATION = "location_protection"
    private const val KEY_A11Y_RESTORE = "a11y_auto_restore"
    private const val KEY_PHONE_USE_SEEN = "phone_use_ever_enabled"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isSilentAudioEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SILENT_AUDIO, false)

    fun setSilentAudioEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SILENT_AUDIO, enabled).apply()
    }

    fun isLocationProtectionEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LOCATION, false)

    fun setLocationProtectionEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LOCATION, enabled).apply()
    }

    fun isA11yRestoreEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_A11Y_RESTORE, true)

    fun setA11yRestoreEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_A11Y_RESTORE, enabled).apply()
    }

    fun wasPhoneUseEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PHONE_USE_SEEN, false)

    fun markPhoneUseEnabled(context: Context) {
        if (!wasPhoneUseEnabled(context)) {
            prefs(context).edit().putBoolean(KEY_PHONE_USE_SEEN, true).apply()
        }
    }
}
