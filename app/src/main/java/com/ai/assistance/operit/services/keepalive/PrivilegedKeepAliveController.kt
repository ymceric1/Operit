package com.ai.assistance.operit.services.keepalive

import android.content.Context
import android.os.Process
import com.ai.assistance.operit.core.tools.system.AndroidPermissionLevel
import com.ai.assistance.operit.core.tools.system.shell.ShellExecutor
import com.ai.assistance.operit.core.tools.system.shell.ShellExecutorFactory
import com.ai.assistance.operit.util.AppLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 用 adb / Shizuku（shell uid 2000）及以上权限把系统的“省电—冻结—断网”三类限制显式放开。
 *
 * 只有拿到 DEBUGGER（Shizuku / shell）、ADMIN 或 ROOT 执行器时才动手；
 * 权限不足时不做任何操作，也不改写系统设置。
 *
 * 命令全部幂等：重复执行只会覆盖成同一状态，因此可以在启动、网络切换、保活开关打开时反复调用。
 */
class PrivilegedKeepAliveController(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    data class Step(
        val purpose: String,
        val command: String,
        val success: Boolean,
        val output: String,
    )

    data class Report(
        val level: AndroidPermissionLevel,
        val appliedAtMs: Long,
        val steps: List<Step>,
    ) {
        val successCount: Int
            get() = steps.count { it.success }
    }

    private val _report = MutableStateFlow<Report?>(null)
    val report: StateFlow<Report?> = _report.asStateFlow()

    private val applying = AtomicBoolean(false)

    /** 权限是否足以执行特权保活。 */
    fun hasPrivilegedAccess(): Boolean {
        val (executor, status) = ShellExecutorFactory.getHighestAvailableExecutor(context)
        if (!status.granted) return false
        return executor.getPermissionLevel().ordinal >= AndroidPermissionLevel.DEBUGGER.ordinal
    }

    /**
     * 应用整套保活策略。已有一份报告时直接复用，除非 [force] 为 true。
     */
    fun ensureApplied(force: Boolean = false) {
        if (!force && _report.value != null) return
        if (!applying.compareAndSet(false, true)) return
        scope.launch {
            try {
                val (executor, status) = ShellExecutorFactory.getHighestAvailableExecutor(context)
                if (!status.granted ||
                    executor.getPermissionLevel().ordinal <
                        AndroidPermissionLevel.DEBUGGER.ordinal
                ) {
                    AppLogger.i(
                        TAG,
                        "跳过特权保活: executor=${executor.getPermissionLevel()}, reason=${status.reason}",
                    )
                    return@launch
                }
                val steps = mutableListOf<Step>()
                for (plan in buildPlan(executor)) {
                    val result = executor.executeCommand(plan.command)
                    val output = (result.stdout + result.stderr).trim().take(200)
                    steps +=
                        Step(
                            purpose = plan.purpose,
                            command = plan.command,
                            success = result.success,
                            output = output,
                        )
                }
                val report = Report(executor.getPermissionLevel(), System.currentTimeMillis(), steps)
                _report.value = report
                AppLogger.i(
                    TAG,
                    "特权保活已应用: level=${report.level}, success=${report.successCount}/${report.steps.size}, " +
                        "failed=${report.steps.filterNot { it.success }.map { it.purpose }}",
                )
            } catch (e: Exception) {
                AppLogger.e(TAG, "应用特权保活失败", e)
            } finally {
                applying.set(false)
            }
        }
    }

    /** 网络切换 / 飞行模式恢复后重新对齐状态。 */
    fun reapplyOnNetworkChange() {
        ensureApplied(force = true)
    }

    private data class Plan(val purpose: String, val command: String)

    private fun buildPlan(executor: ShellExecutor): List<Plan> {
        val pkg = context.packageName
        val uid = Process.myUid()
        val plans =
            mutableListOf(
                Plan("加入 Doze 白名单", "cmd deviceidle whitelist +$pkg"),
                Plan("Standby 置为 active", "am set-standby-bucket $pkg active"),
                Plan("允许后台运行 appop", "cmd appops set $pkg RUN_IN_BACKGROUND allow"),
                Plan("允许任意后台 appop", "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow"),
                Plan("允许后台持锁 appop", "cmd appops set $pkg WAKE_LOCK allow"),
                Plan("允许前台服务启动 appop", "cmd appops set $pkg START_FOREGROUND allow"),
                Plan(
                    "加入数据省电白名单",
                    "cmd netpolicy add restrict-background-whitelist $uid",
                ),
            )
        if (executor.getPermissionLevel().ordinal >= AndroidPermissionLevel.ADMIN.ordinal) {
            plans +=
                Plan(
                    "关闭应用非活跃状态",
                    "am set-inactive $pkg false",
                )
            plans +=
                Plan(
                    "授予通知权限",
                    "pm grant $pkg android.permission.POST_NOTIFICATIONS",
                )
        }
        return plans
    }

    companion object {
        private const val TAG = "PrivilegedKeepAlive"
    }
}
