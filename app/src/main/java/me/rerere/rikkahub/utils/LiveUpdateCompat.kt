package me.rerere.rikkahub.utils

import android.os.Build

/**
 * 各厂商对 Android 16 标准 Live Update（推广的常驻通知）的展示入口：
 * OPPO/一加/真我 => 流体云，vivo/iQOO => 原子岛，三星 => Now Bar，Google => Live Updates。
 * 四家都直接读取标准 API，不需要私有通知模板；只有 ColorOS 16 的详情行会被非空 subText 覆盖，需要单独避让。
 */
internal enum class LiveUpdateVendor {
    XIAOMI,
    OPPO,
    VIVO,
    HONOR,
    SAMSUNG,
    GOOGLE,
    OTHER,
}

internal fun liveUpdateVendorOf(manufacturer: String?, brand: String?): LiveUpdateVendor =
    matchLiveUpdateVendor(manufacturer) ?: matchLiveUpdateVendor(brand) ?: LiveUpdateVendor.OTHER

private fun matchLiveUpdateVendor(name: String?): LiveUpdateVendor? {
    val normalized = name?.trim()?.lowercase().orEmpty()
    if (normalized.isEmpty()) return null
    fun any(vararg keys: String) = keys.any(normalized::startsWith)
    return when {
        any("xiaomi", "redmi", "poco") -> LiveUpdateVendor.XIAOMI
        any("oppo", "oneplus", "realme") -> LiveUpdateVendor.OPPO
        any("vivo", "iqoo") -> LiveUpdateVendor.VIVO
        any("honor", "hihonor") -> LiveUpdateVendor.HONOR
        any("samsung") -> LiveUpdateVendor.SAMSUNG
        any("google") -> LiveUpdateVendor.GOOGLE
        else -> null
    }
}

internal val currentLiveUpdateVendor: LiveUpdateVendor
    get() = liveUpdateVendorOf(Build.MANUFACTURER, Build.BRAND)

/**
 * ColorOS 16 会把 Live Update 的详情行换成任何非空的 subText（借鉴 DSH Go 的 liveBadgeInBody 处理）。
 * 其他厂商（含 vivo OriginOS、三星 One UI、Pixel）没有这个问题，继续用 subText 显示“正在思考/写作/工具”状态。
 */
internal fun colorOsReplacesLiveUpdateDetail(vendor: LiveUpdateVendor, sdk: Int): Boolean =
    vendor == LiveUpdateVendor.OPPO && sdk >= Build.VERSION_CODES.BAKLAVA

internal fun shouldUseLiveUpdateSubText(
    vendor: LiveUpdateVendor = currentLiveUpdateVendor,
    sdk: Int = Build.VERSION.SDK_INT,
): Boolean = !colorOsReplacesLiveUpdateDetail(vendor, sdk)
