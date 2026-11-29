package com.ai.assistance.operit.services.liveactivity

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import com.ai.assistance.operit.util.AppLogger

/** 通知动作（语音悬浮窗、唤醒开关、退出、取消）。 */
data class LiveActivityAction(
    val iconResId: Int,
    val title: CharSequence,
    val pendingIntent: PendingIntent,
)

/**
 * 通知的静态部分：频道、标题、点击意图与动作。
 *
 * 动态部分（轮数、工具数、耗时）全部由 [LiveActivitySnapshot] 提供，
 * 这样服务侧只需要描述“这条通知是谁”，渲染逻辑集中在 [LiveActivityNotifier]。
 */
data class LiveActivitySpec(
    val channelId: String,
    val title: CharSequence,
    val contentIntent: PendingIntent?,
    val actions: List<LiveActivityAction> = emptyList(),
)

/**
 * 统一构建常驻通知：Android 16 上同时是流体云 / 实时活动的数据源。
 *
 * 单一路径，不区分“降级实现”：低版本系统不会进入 API 36 分支，
 * 但仍使用同一套文案、同一个 [LiveActivitySnapshot] 与同一个通知 id。
 */
object LiveActivityNotifier {

    private const val TAG = "LiveActivityNotifier"

    fun build(
        context: Context,
        spec: LiveActivitySpec,
        snapshot: LiveActivitySnapshot,
        nowMs: Long,
    ): Notification {
        val collapsed = LiveActivityFormatter.collapsedText(context, snapshot, nowMs)
        val expanded = LiveActivityFormatter.expandedText(context, snapshot, nowMs)
        val shortText = LiveActivityFormatter.shortCriticalText(context, snapshot, nowMs)

        val builder =
            Notification.Builder(context, spec.channelId)
                .setSmallIcon(com.ai.assistance.operit.R.drawable.ic_operit_capsule)
                .setContentTitle(spec.title)
                .setContentText(collapsed)
                .setSubText(shortText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setAutoCancel(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(true)

        if (snapshot.isBusy) {
            val startedAt = snapshot.runtime.startedAtMs
            builder.setWhen(if (startedAt > 0L) startedAt else nowMs)
            builder.setUsesChronometer(true)
            builder.setChronometerCountDown(false)
        } else {
            builder.setWhen(nowMs)
            builder.setUsesChronometer(false)
        }

        spec.contentIntent?.let { builder.setContentIntent(it) }

        spec.actions.forEach { action ->
            builder.addAction(
                Notification.Action.Builder(
                        Icon.createWithResource(context, action.iconResId),
                        action.title,
                        action.pendingIntent,
                    )
                    .build()
            )
        }

        applyLiveUpdate(builder, context, snapshot, collapsed, expanded, shortText)
        val notification = builder.build()
        if (Build.VERSION.SDK_INT >= FluidCloudPlatform.API_LIVE_UPDATE) {
            // 真机排查用：系统认为这条通知是否具备被提升为实时活动的特征
            AppLogger.d(
                TAG,
                "live update: promotable=${notification.hasPromotableCharacteristics()}, " +
                    "busy=${snapshot.isBusy}, short='$shortText', collapsed='$collapsed'",
            )
        }
        return notification
    }

    /**
     * Android 16 的实时活动字段（签名已按 platform-36 的 android.jar 核对）。
     *
     * 这一层是 ColorOS 16 流体云的直接数据源：
     * - `Builder#setShortCriticalText` 决定胶囊里的短文本；
     * - `Notification.ProgressStyle` 决定展开后的活动卡片；
     * - `Notification.FLAG_PROMOTED_ONGOING` 决定系统是否把这条常驻通知提升为实时活动。
     *
     * ProgressStyle 只有进度类 setter（没有 primary/secondary label），
     * 因此轮数与工具数的文案走 builder 的 contentText / subText / BigTextStyle。
     */
    private fun applyLiveUpdate(
        builder: Notification.Builder,
        context: Context,
        snapshot: LiveActivitySnapshot,
        collapsed: String,
        expanded: String,
        shortText: String,
    ) {
        if (Build.VERSION.SDK_INT < FluidCloudPlatform.API_LIVE_UPDATE) {
            builder.setStyle(Notification.BigTextStyle().bigText(expanded))
            return
        }

        builder.setShortCriticalText(shortText)
        builder.setStyle(Notification.BigTextStyle().bigText(expanded))

        if (snapshot.isBusy) {
            val progressStyle =
                Notification.ProgressStyle()
                    .setStyledByProgress(false)
                    .setProgressIndeterminate(true)
            builder.setStyle(progressStyle)
            builder.setFlag(Notification.FLAG_PROMOTED_ONGOING, true)
        }
    }
}
