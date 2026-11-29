package com.ai.assistance.operit.services.keepalive

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 网络侧的保活与自愈。
 *
 * 两部分职责：
 * 1. 生成期间持有一把带超时的 PARTIAL_WAKE_LOCK，避免熄屏后 CPU 睡死导致流式响应断在半路；
 * 2. 监听默认网络，一旦从“不可用”恢复为“可用”，回调上层重新对齐特权保活策略并触发一次重连，
 *    这样从飞行模式 / 弱网 / 切换 Wi-Fi 回来时不需要用户手动点。
 *
 * 唤醒锁在 [busy] 变为 false 时立即释放，不做“只在空闲时兜底”的常驻持锁。
 */
class NetworkHoldGuard(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val powerManager =
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null

    private var renewalJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val _networkAvailable = MutableStateFlow(true)
    val networkAvailable: StateFlow<Boolean> = _networkAvailable.asStateFlow()

    fun start(onNetworkRestored: () -> Unit) {
        if (networkCallback != null) return
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val wasDown = !_networkAvailable.value
                    _networkAvailable.value = true
                    AppLogger.d(TAG, "网络可用: $network")
                    if (wasDown) {
                        onNetworkRestored()
                    }
                }

                override fun onLost(network: Network) {
                    _networkAvailable.value = false
                    AppLogger.w(TAG, "网络丢失: $network")
                }

                override fun onUnavailable() {
                    _networkAvailable.value = false
                }
            }
        networkCallback = callback
        try {
            manager.registerDefaultNetworkCallback(callback)
        } catch (e: Exception) {
            networkCallback = null
            AppLogger.e(TAG, "注册网络回调失败", e)
        }
    }

    fun stop() {
        release()
        val callback = networkCallback ?: return
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        networkCallback = null
        try {
            manager?.unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            AppLogger.e(TAG, "注销网络回调失败", e)
        }
    }

    /** 生成期间持锁，空闲立即释放。 */
    fun updateBusy(busy: Boolean) {
        if (busy) {
            acquireWakeLock()
            startRenewal()
        } else {
            release()
        }
    }

    private fun acquireWakeLock() {
        val pm = powerManager ?: return
        if (wakeLock?.isHeld == true) return
        val lock =
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
            }
        try {
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = lock
            AppLogger.d(TAG, "已获取生成期唤醒锁")
        } catch (e: Exception) {
            AppLogger.e(TAG, "获取唤醒锁失败", e)
        }
    }

    private fun startRenewal() {
        if (renewalJob?.isActive == true) return
        renewalJob =
            scope.launch {
                while (true) {
                    delay(WAKE_LOCK_RENEW_MS)
                    val lock = wakeLock ?: return@launch
                    if (!lock.isHeld) {
                        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                        AppLogger.d(TAG, "续期生成期唤醒锁")
                    }
                }
            }
    }

    private fun release() {
        renewalJob?.cancel()
        renewalJob = null
        val lock = wakeLock ?: return
        wakeLock = null
        try {
            if (lock.isHeld) lock.release()
            AppLogger.d(TAG, "已释放生成期唤醒锁")
        } catch (e: Exception) {
            AppLogger.e(TAG, "释放唤醒锁失败", e)
        }
    }

    companion object {
        private const val TAG = "NetworkHoldGuard"
        private const val WAKE_LOCK_TAG = "Operit::generation"
        private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val WAKE_LOCK_RENEW_MS = 10L * 60L * 1000L
    }
}
