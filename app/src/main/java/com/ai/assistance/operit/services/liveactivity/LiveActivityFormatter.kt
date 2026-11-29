package com.ai.assistance.operit.services.liveactivity

import android.content.Context
import com.ai.assistance.operit.R

/**
 * 把 [LiveActivitySnapshot] 渲染成各层级需要的文案。
 *
 * 约定：
 * - 胶囊短文本（short critical text）只放“阶段 + 秒数”，保证系统胶囊宽度稳定；
 * - 通知收合态放“轮数 · 工具数 · 耗时”；
 * - 展开态逐行列出轮数、工具调用、模型、token 与后台职责。
 */
object LiveActivityFormatter {

    /** 纯函数，便于单元测试：毫秒 → `12s` / `1m05s` / `1h02m`。 */
    fun elapsedText(elapsedMs: Long): String {
        val totalSeconds = (elapsedMs / 1000L).coerceAtLeast(0L)
        val seconds = totalSeconds % 60L
        val minutes = (totalSeconds / 60L) % 60L
        val hours = totalSeconds / 3600L
        return when {
            hours > 0L -> String.format("%dh%02dm", hours, minutes)
            minutes > 0L -> String.format("%dm%02ds", minutes, seconds)
            else -> String.format("%ds", seconds)
        }
    }

    fun phaseLabel(context: Context, snapshot: LiveActivitySnapshot): String {
        return when (snapshot.phase) {
            LiveActivityPhase.CONNECTING -> context.getString(R.string.live_activity_phase_connecting)
            LiveActivityPhase.GENERATING -> context.getString(R.string.live_activity_phase_generating)
            LiveActivityPhase.TOOL -> context.getString(R.string.live_activity_phase_tool)
            LiveActivityPhase.SUMMARIZING ->
                context.getString(R.string.live_activity_phase_summarizing)
            LiveActivityPhase.DONE -> context.getString(R.string.live_activity_phase_done)
            LiveActivityPhase.ERROR -> context.getString(R.string.live_activity_phase_error)
            LiveActivityPhase.IDLE -> context.getString(R.string.live_activity_phase_idle)
        }
    }

    /** 系统胶囊里的短文本，例如 `生成 12s`、`工具 3`。 */
    fun shortCriticalText(
        context: Context,
        snapshot: LiveActivitySnapshot,
        nowMs: Long,
    ): String {
        if (!snapshot.isBusy) {
            return context.getString(R.string.live_activity_phase_idle)
        }
        val elapsed = elapsedText(snapshot.elapsedMs(nowMs))
        return when (snapshot.phase) {
            LiveActivityPhase.TOOL ->
                context.getString(
                    R.string.live_activity_short_tool,
                    (snapshot.runtime.toolName
                        ?: context.getString(R.string.live_activity_phase_tool))
                        .take(12),
                )
            LiveActivityPhase.SUMMARIZING ->
                context.getString(R.string.live_activity_short_summarizing)
            LiveActivityPhase.CONNECTING ->
                context.getString(R.string.live_activity_short_connecting, elapsed)
            else -> context.getString(R.string.live_activity_short_generating, elapsed)
        }
    }

    /** 通知收合态正文：`第 3 轮 · 工具 2 · 12s`。 */
    fun collapsedText(
        context: Context,
        snapshot: LiveActivitySnapshot,
        nowMs: Long,
    ): String {
        if (!snapshot.isBusy) {
            return idleText(context, snapshot)
        }
        return context.getString(
            R.string.live_activity_collapsed,
            snapshot.rounds.coerceAtLeast(0),
            snapshot.toolCalls.coerceAtLeast(0),
            elapsedText(snapshot.elapsedMs(nowMs)),
        )
    }

    /** 通知展开态正文。 */
    fun expandedText(
        context: Context,
        snapshot: LiveActivitySnapshot,
        nowMs: Long,
    ): String {
        if (!snapshot.isBusy) {
            return idleText(context, snapshot)
        }
        val lines = mutableListOf<String>()
        lines +=
            context.getString(
                R.string.live_activity_expanded_rounds,
                snapshot.rounds.coerceAtLeast(0),
                snapshot.toolCalls.coerceAtLeast(0),
            )
        lines +=
            context.getString(
                R.string.live_activity_expanded_phase,
                phaseLabel(context, snapshot),
                elapsedText(snapshot.elapsedMs(nowMs)),
                snapshot.runtime.toolName?.take(32) ?: "-",
            )
        if (!snapshot.modelName.isNullOrBlank()) {
            lines +=
                context.getString(
                    R.string.live_activity_expanded_model,
                    snapshot.modelName,
                )
        }
        if (snapshot.outputTokens > 0L || snapshot.contextWindowRatio > 0f) {
            lines +=
                context.getString(
                    R.string.live_activity_expanded_tokens,
                    snapshot.outputTokens.coerceAtLeast(0L),
                    (snapshot.contextWindowRatio.coerceIn(0f, 1f) * 100f).toInt(),
                )
        }
        val duties = backgroundDuties(context, snapshot)
        if (duties.isNotEmpty()) {
            lines += context.getString(R.string.live_activity_expanded_duties, duties.joinToString(" · "))
        }
        return lines.joinToString("\n")
    }

    private fun backgroundDuties(
        context: Context,
        snapshot: LiveActivitySnapshot,
    ): List<String> {
        val duties = mutableListOf<String>()
        val port = snapshot.externalHttpPort
        if (port != null) {
            duties += context.getString(R.string.live_activity_duty_http, port)
        }
        if (snapshot.wakeListening) {
            duties +=
                if (snapshot.wakeSuspended) {
                    context.getString(R.string.live_activity_duty_wake_suspended)
                } else {
                    context.getString(R.string.live_activity_duty_wake_listening)
                }
        }
        if (snapshot.backgroundKeepAlive) {
            duties += context.getString(R.string.live_activity_duty_keep_alive)
        }
        return duties
    }

    private fun idleText(context: Context, snapshot: LiveActivitySnapshot): String {
        val port = snapshot.externalHttpPort
        if (port != null) {
            return context.getString(R.string.service_running_http_listening, port)
        }
        return context.getString(R.string.live_activity_idle_keep_alive)
    }
}
