package com.ai.assistance.operit.services.liveactivity

import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * 判定当前系统对“实时活动 / 流体云”的支持层级。
 *
 * ColorOS 的流体云（Fluid Cloud）在 ColorOS 16（Android 16）上直接消费 Android 16 的标准
 * 实时活动（promoted ongoing notification）；ColorOS 14 / 15 的流体云只对系统应用与
 * 白名单应用开放，第三方应用只能拿到普通的常驻通知胶囊。
 *
 * 因此这里只做三档能力判定，渲染层据此决定往通知里塞哪些字段：
 * - [Tier.PROMOTED]：系统接受 promoted ongoing，胶囊 / 展开态由系统渲染；
 * - [Tier.LEGACY_CAPSULE]：ColorOS 14 / 15，常驻通知 + 计时器，由 ColorOS 决定是否上云；
 * - [Tier.PLAIN]：其它系统，只渲染标准常驻通知。
 */
object FluidCloudPlatform {

    enum class Tier {
        PLAIN,
        LEGACY_CAPSULE,
        PROMOTED,
    }

    /** Android 16 引入实时活动（promoted ongoing notification）的 API 级别。 */
    const val API_LIVE_UPDATE = 36

    private val OPLUS_MANUFACTURERS = setOf("oppo", "oneplus", "realme", "oplus")

    fun tier(context: Context): Tier {
        if (Build.VERSION.SDK_INT >= API_LIVE_UPDATE && canPostPromoted(context)) {
            return Tier.PROMOTED
        }
        if (isOplusDevice()) {
            return Tier.LEGACY_CAPSULE
        }
        return Tier.PLAIN
    }

    /** 系统是否允许本应用把常驻通知提升为实时活动。 */
    fun canPostPromoted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < API_LIVE_UPDATE) return false
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false
        if (!manager.areNotificationsEnabled()) return false
        return manager.canPostPromotedNotifications()
    }

    fun isOplusDevice(): Boolean {
        return Build.MANUFACTURER.lowercase() in OPLUS_MANUFACTURERS
    }

    /**
     * 尽力读出 ColorOS 版本号，仅用于日志与诊断。
     * 读不到时返回 null，不影响任何渲染路径。
     */
    fun colorOsVersion(): String? {
        if (!isOplusDevice()) return null
        val display = Build.DISPLAY.orEmpty()
        val marker = "ColorOS"
        val index = display.indexOf(marker)
        if (index >= 0) {
            val tail = display.substring(index + marker.length).trim()
            if (tail.isNotEmpty()) return tail.take(16)
        }
        return Build.VERSION.RELEASE
    }

    fun describe(): String {
        return "sdk=${Build.VERSION.SDK_INT}, manufacturer=${Build.MANUFACTURER}, " +
            "colorOs=${colorOsVersion() ?: "-"}"
    }
}
