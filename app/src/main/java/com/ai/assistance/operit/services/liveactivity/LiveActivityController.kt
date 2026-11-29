package com.ai.assistance.operit.services.liveactivity

import android.content.Context
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.util.AppLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 前台服务之外的前台职责快照（服务自己知道、聊天运行时不知道的那部分）。
 */
data class LiveActivityServiceFacts(
    val characterName: String? = null,
    val modelName: String? = null,
    val outputTokens: Long = 0L,
    val contextWindowRatio: Float = 0f,
    val externalHttpPort: Int? = null,
    val wakeListening: Boolean = false,
    val wakeSuspended: Boolean = false,
    val backgroundKeepAlive: Boolean = false,
)

/**
 * 把聊天运行时统计 + 服务职责合成 [LiveActivitySnapshot]，并按秒驱动通知重建。
 *
 * 设计要点：
 * - 秒级刷新只发生在“有会话在跑”时，空闲时由事件驱动，避免无意义唤醒；
 * - 刷新统一走 [renderer]，服务侧的 notice 构建逻辑只有一份；
 * - 快照是纯数据，注入刷新器后与 Android 通知 API 解耦，便于单测。
 */
class LiveActivityController(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val holder: ChatRuntimeHolder
        get() = ChatRuntimeHolder.getInstance(context)

    private val _snapshot = MutableStateFlow(LiveActivitySnapshot())
    val snapshot: StateFlow<LiveActivitySnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var facts = LiveActivityServiceFacts()

    private var renderer: (() -> Unit)? = null
    private var observeJob: Job? = null
    private var tickerJob: Job? = null
    private val started = AtomicBoolean(false)

    fun setRenderer(renderer: () -> Unit) {
        this.renderer = renderer
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        observeJob =
            scope.launch {
                holder.liveActivity.collect { runtime ->
                    publish(runtime)
                }
            }
        tickerJob =
            scope.launch {
                while (true) {
                    delay(TICK_INTERVAL_MS)
                    if (_snapshot.value.isBusy) {
                        renderer?.invoke()
                    }
                }
            }
        AppLogger.d(TAG, "实时活动控制器已启动: ${FluidCloudPlatform.describe()}")
    }

    fun stop() {
        started.set(false)
        observeJob?.cancel()
        observeJob = null
        tickerJob?.cancel()
        tickerJob = null
    }

    fun updateFacts(newFacts: LiveActivityServiceFacts) {
        if (facts == newFacts) return
        facts = newFacts
        publish(holder.liveActivity.value)
    }

    /** 由服务在自身状态变化（HTTP 端口、唤醒监听、保活开关）时调用。 */
    fun refreshNow() {
        publish(holder.liveActivity.value)
        renderer?.invoke()
    }

    fun currentSnapshot(): LiveActivitySnapshot {
        val runtime = holder.liveActivity.value
        return LiveActivitySnapshot(
            runtime = runtime,
            characterName = facts.characterName,
            modelName = facts.modelName,
            outputTokens = facts.outputTokens,
            contextWindowRatio = facts.contextWindowRatio,
            externalHttpPort = facts.externalHttpPort,
            wakeListening = facts.wakeListening,
            wakeSuspended = facts.wakeSuspended,
            backgroundKeepAlive = facts.backgroundKeepAlive,
        )
    }

    private fun publish(runtime: LiveActivityRuntimeState) {
        val core = holder.getCore(ChatRuntimeSlot.MAIN)
        val inputTokens = core.cumulativeInputTokensFlow.value
        val outputTokens = core.cumulativeOutputTokensFlow.value
        val windowLimit = core.contextLength.value
        val ratio =
            if (windowLimit > 0f) {
                ((inputTokens + outputTokens).toFloat() / windowLimit).coerceIn(0f, 1f)
            } else {
                0f
            }
        val next =
            LiveActivitySnapshot(
                runtime = runtime,
                characterName = facts.characterName,
                modelName = facts.modelName,
                outputTokens = outputTokens,
                contextWindowRatio = ratio,
                externalHttpPort = facts.externalHttpPort,
                wakeListening = facts.wakeListening,
                wakeSuspended = facts.wakeSuspended,
                backgroundKeepAlive = facts.backgroundKeepAlive,
            )
        if (next == _snapshot.value) return
        _snapshot.value = next
        renderer?.invoke()
    }

    companion object {
        private const val TAG = "LiveActivityController"

        /** 胶囊与通知的秒级刷新周期。 */
        const val TICK_INTERVAL_MS = 1000L
    }
}
