package com.ai.assistance.operit.services.liveactivity

/** 流体云 / 实时活动胶囊展示的阶段。 */
enum class LiveActivityPhase {
    /** 当前没有正在执行的会话请求。 */
    IDLE,
    /** 已发出请求，等待首个响应块。 */
    CONNECTING,
    /** 模型正在产出内容。 */
    GENERATING,
    /** 正在执行工具调用。 */
    TOOL,
    /** 正在做上下文总结 / 记忆整理。 */
    SUMMARIZING,
    /** 本轮已结束，胶囊短暂停留展示结果。 */
    DONE,
    /** 本轮以错误收尾。 */
    ERROR,
}

/**
 * ChatRuntimeHolder 汇总出的、与 UI 无关的运行时统计。
 *
 * 这里只描述“聊天运行时正在做什么”，不描述前台服务自己的职责（外部 HTTP、唤醒监听等），
 * 后者由 [LiveActivitySnapshot] 叠加，避免运行时状态被服务状态污染。
 */
data class LiveActivityRuntimeState(
    val phase: LiveActivityPhase = LiveActivityPhase.IDLE,
    val rounds: Int = 0,
    val toolCalls: Int = 0,
    val activeConversations: Int = 0,
    val toolName: String? = null,
    val startedAtMs: Long = 0L,
) {
    val isBusy: Boolean
        get() = phase != LiveActivityPhase.IDLE && phase != LiveActivityPhase.DONE
}

/**
 * 一条可以在状态栏 / 流体云 / 通知中心统一渲染的实时活动快照。
 *
 * 快照是不可变数据，渲染层（[LiveActivityNotifier]）每秒用新的快照重建通知，
 * 因此“生成时间”不需要任何回调穿透到聊天链路。
 */
data class LiveActivitySnapshot(
    val runtime: LiveActivityRuntimeState = LiveActivityRuntimeState(),
    val characterName: String? = null,
    val modelName: String? = null,
    val outputTokens: Long = 0L,
    val contextWindowRatio: Float = 0f,
    val externalHttpPort: Int? = null,
    val wakeListening: Boolean = false,
    val wakeSuspended: Boolean = false,
    val backgroundKeepAlive: Boolean = false,
) {
    val isBusy: Boolean
        get() = runtime.isBusy

    val rounds: Int
        get() = runtime.rounds

    val toolCalls: Int
        get() = runtime.toolCalls

    val phase: LiveActivityPhase
        get() = runtime.phase

    /** 有前台职责需要保持通知常驻时返回 true。 */
    val hasPersistentResponsibility: Boolean
        get() = isBusy || wakeListening || backgroundKeepAlive || externalHttpPort != null

    fun elapsedMs(nowMs: Long): Long {
        val startedAt = runtime.startedAtMs
        if (!isBusy || startedAt <= 0L) return 0L
        return (nowMs - startedAt).coerceAtLeast(0L)
    }
}
