---
For_Agent: 方案文档，记录当前实现；未完成的验收项保留在计划清单中
---

# ColorOS 流体云实时活动

## 计划清单

- [x] 新增 `services/liveactivity` 包，定义快照、平台判定、文案、通知与控制器
- [x] 新增 `services/keepalive` 包，定义特权保活与网络 / 唤醒锁守卫
- [x] `ChatRuntimeHolder` 聚合两套 Core 的阶段、轮数、工具数并暴露 `liveActivity` 流
- [x] `LiveActivityController` 订阅聚合流，合成 `LiveActivitySnapshot`
- [x] `LiveActivityNotifier` 构建唯一一条常驻通知，Android 16 分支写入实时活动字段
- [x] 1s ticker 只在 busy 时驱动重建，空闲交给事件
- [x] `setUsesChronometer` 让系统自己走秒，避免为跳秒重建通知
- [x] 生成期唤醒锁，30 分钟超时与 10 分钟续期，空闲立即释放
- [x] 特权保活命令按权限级别分级执行，网络恢复后重放
- [ ] 阶段收尾的 `DONE` / `ERROR` 尚未有写入方，见第五节
- [ ] 真机 ColorOS 16 验收胶囊与展开态
- [ ] 真机 ColorOS 14 / 15 验收常驻通知文案
- [ ] `targetSdk` 提到 36 并声明 `POST_PROMOTED_NOTIFICATIONS`，属发布决策

---

## 一、目标与边界

目标只有一条：让 Operit 的常驻通知在 ColorOS 16 上变成流体云胶囊，在旧版本上是一条信息完整、读得懂在干什么的常驻通知。

边界同样明确：不做兜底，不做第二套实现。全应用只有 `LiveActivityNotifier.build` 一条通知构建路径，低版本系统只跳过 API 36 专有字段，文案、数据源、通知 id 与 channel 完全一致。旧路径里 `NotificationCompat` 拼装正文的那段代码被删除，而不是保留成“低版本走这里”。

## 二、模块结构

```
app/src/main/java/com/ai/assistance/operit/services/
	liveactivity/
		LiveActivitySnapshot.kt     阶段枚举、运行时状态、快照
		FluidCloudPlatform.kt       平台三档判定与能力探测
		LiveActivityFormatter.kt    胶囊 / 收合 / 展开三层文案
		LiveActivityNotifier.kt     通知构建与 API 36 字段
		LiveActivityController.kt   订阅、合成、按秒驱动刷新
	keepalive/
		PrivilegedKeepAliveController.kt  特权命令计划与执行报告
		NetworkHoldGuard.kt              唤醒锁与网络恢复回调
```

职责切得很硬：Formatter 只做纯文案，Notifier 只碰 `Notification.Builder`，Controller 只做流合成与节流，Platform 只回答“这台机器算哪一档”。任何一层都拿不到另一层的内部状态。

## 三、数据流

```
ChatServiceCore (MAIN / FLOATING)
	inputProcessingStateByChatId
	currentTurnToolInvocationCountByChatId
	currentTurnRoundCountByChatId
	activeStreamingChatIds
	↓ combine 两套 Core
ChatRuntimeHolder.liveActivity : StateFlow<LiveActivityRuntimeState>
	↓ 叠加服务侧事实
LiveActivityController.publish → LiveActivitySnapshot
	↓ 变化才触发 renderer
AIForegroundService.refreshServiceNotification()
	↓
LiveActivityNotifier.build(Notification id=1, channel=AI_SERVICE_CHANNEL)
```

`ChatRuntimeHolder.observeLiveActivity` 把每个 Core 的四条流合成一个 `RuntimeSlice`，再用 `combine` 合并两套 Core 的集合与计数。合并规则是并集加求和：活跃 chat 取并集，工具数与轮数按活跃 chat 求和，因此主聊天与悬浮窗同时跑两个会话时，胶囊显示的是两条会话的合计。

阶段由 `resolveLiveActivityPhase` 判定，优先级从高到低：

1. 没有活跃 chat，`IDLE`
2. 任一活跃 chat 处于 `ExecutingTool`、`ToolProgress` 或 `ProcessingToolResult`，`TOOL`
3. 任一活跃 chat 处于 `Summarizing`，`SUMMARIZING`
4. 所有活跃 chat 都还在 `Connecting`，`CONNECTING`
5. 其余情况，`GENERATING`

起始时间在首次进入非空闲时打点，回到空闲时归零，所以“已用 12s”是这一轮真实的持续时长，不是通知对象的存活时长。

`LiveActivityController` 在合成快照时还会读 `MAIN` Core 的累计 token 与上下文长度，算出 `contextWindowRatio`，并叠加服务自己知道的事实：角色名、外部 HTTP 端口、唤醒监听状态、后台保活开关。快照是不可变数据，相等就不发布，避免重复重建通知。

## 四、文案层级

三层文案由 `LiveActivityFormatter` 生成，全部走 `strings.xml`，没有硬编码中文。

胶囊短文本，进 `setShortCriticalText`，只放阶段加秒数，保证宽度稳定：

- 生成阶段 `生成 12s`
- 连接阶段 `连接 3s`
- 工具阶段 `工具 文件名`，工具名截 12 字
- 总结阶段固定 `总结中`

收合态，通知正文，一行说完：

- `第 3 轮 · 工具 2 · 12s`

展开态，多行：

- 第几轮、工具调用几次
- 当前阶段、已用时间、正在跑的工具名，工具名截 32 字
- 模型名，有才写
- 输出 token 数与上下文占用百分比
- 后台职责，例如 `外部 HTTP :8080 · 唤醒监听中 · 后台保活`

耗时格式由 `elapsedText` 统一：一分钟以内 `12s`，一小时以内 `1m05s`，更长 `1h02m`。空闲时正文退回服务职责描述，有外部 HTTP 端口就写端口，否则写后台常驻。

## 五、刷新策略

两条机制叠在一起，各管一段。

第一条是 1s ticker，在 `LiveActivityController.start` 里启动。它每秒醒来一次，先判断当前快照是否 busy，只在 busy 时调用 renderer。空闲时它照样每秒醒来，但只做一次布尔判断，不重建通知，不碰 NotificationManager。

第二条是事件驱动。`ChatRuntimeHolder.liveActivity` 每次发新值都会走 `publish`，快照不相等就立即重建；服务侧状态变化通过 `updateFacts` 或 `refreshNow` 触发同样的路径。busy 变 false 的那一刻由这条路径负责把通知切回空闲文案，不依赖 ticker 的下一拍。

第三条是 `setUsesChronometer`。busy 时通知以 `startedAtMs` 作为 `setWhen`，打开计时器且不倒计时。这样秒数由 SystemUI 自己走，即使 ticker 因为主线程繁忙晚了几十毫秒，用户看到的秒针也不会卡顿或跳变。

三者如何配合：视觉上的秒针交给系统计时器，文本里嵌的秒数交给 ticker 重建，状态切换交给事件。ticker 的存在是为了让“第 3 轮 · 工具 2 · 12s”这类整串文案跟得上，而计时器保证即使文案暂时没刷新，胶囊上的时间也不会停。两者互不替代，缺一个就会出现“秒数不动”或者“为了跳秒每秒重建两次通知”。

## 六、保活策略矩阵

`PrivilegedKeepAliveController.ensureApplied` 先取 `ShellExecutorFactory.getHighestAvailableExecutor`，只有权限达到 `DEBUGGER` 及以上才动手，否则只记一条日志，不改任何系统状态。命令逐条执行并记录结果，`Report` 里带权限级别、时间戳与每条命令的成败。

| 命令 | 目的 | 解决的系统行为 | 执行级别 |
| --- | --- | --- | --- |
| `cmd deviceidle whitelist +PKG` | 加入 Doze 白名单 | 熄屏后 Doze 切断网络与延后任务 | DEBUGGER 及以上 |
| `am set-standby-bucket PKG active` | 待机桶置 active | Standby bucket 对 rare / restricted 桶施加的作业与网络限制 | DEBUGGER 及以上 |
| `cmd appops set PKG RUN_IN_BACKGROUND allow` | 允许后台运行 | appops 层面的后台执行拒绝 | DEBUGGER 及以上 |
| `cmd appops set PKG RUN_ANY_IN_BACKGROUND allow` | 允许任意后台运行 | 更宽的后台启动限制 | DEBUGGER 及以上 |
| `cmd appops set PKG WAKE_LOCK allow` | 允许后台持锁 | appops 拒绝应用获取唤醒锁 | DEBUGGER 及以上 |
| `cmd appops set PKG START_FOREGROUND allow` | 允许启动前台服务 | 后台启动前台服务被拒 | DEBUGGER 及以上 |
| `cmd netpolicy add restrict-background-whitelist UID` | 加入数据省电白名单 | Data Saver 开启时切断后台数据 | DEBUGGER 及以上 |
| `am set-inactive PKG false` | 关闭应用非活跃状态 | Android 标记 inactive 后的强制受限 | ADMIN 及以上 |
| `pm grant PKG android.permission.POST_NOTIFICATIONS` | 授予通知权限 | 用户关闭通知导致胶囊无载体 | ADMIN 及以上 |

幂等性来自命令本身：`whitelist +` 重复添加是同一状态，`set-standby-bucket` 是赋值，`appops set ... allow` 是赋值，`netpolicy add` 重复加入不产生第二条，`set-inactive false` 与 `pm grant` 同理。因此这组命令可以在服务启动、开关切换、网络恢复时反复执行，不需要“执行过就跳过”的簿记。

重放由 `NetworkHoldGuard` 触发：它注册默认网络回调，在 `onAvailable` 时比对上一状态，只有从“不可用”恢复到“可用”才把 `wasDown` 判为真并回调服务，服务转手 `reapplyOnNetworkChange()` 执行一次 `ensureApplied(force = true)`。飞行模式、弱网、Wi-Fi 与蜂窝切换都属于这条路径。`force` 的意义是绕过“已有报告就复用”的短路，因为网络切换可能伴随系统重置。

## 七、唤醒锁策略

`NetworkHoldGuard` 只管生成期：

- busy 为真时取 `PARTIAL_WAKE_LOCK`，标签 `Operit::generation`，超时 30 分钟，关闭引用计数
- 同时启动续期任务，每 10 分钟检查一次，锁已被系统回收才重新 `acquire`，仍然持有就不动
- busy 为假时立即释放并取消续期任务

超时与续期配合的意义：30 分钟是单次持有上限，防止异常退出后锁悬空；10 分钟续期保证长任务不会在 30 分钟处被系统掐断。空闲立即释放保证没有“闲着还攥着锁”的耗电。

## 八、通知构建的单一入口

`LiveActivityNotifier.build` 是唯一构建常驻通知的地方，接收 `LiveActivitySpec` 描述静态部分，包括 channel、标题、点击意图与动作列表，动态部分全部来自快照。

Android 16 以下：`setStyle(Notification.BigTextStyle().bigText(expanded))`，其余字段照常。

Android 16 及以上：先写 `setShortCriticalText(shortText)`；busy 时改用 `Notification.ProgressStyle`（`setStyledByProgress(false)` + `setProgressIndeterminate(true)`），并用 `setFlag(Notification.FLAG_PROMOTED_ONGOING, true)` 申请提升为实时活动；非 busy 时用 `BigTextStyle`，因为空闲态不该占据胶囊。

ProgressStyle 没有 label/status 文案接口，所以轮数、工具数、阶段与秒数一律由 builder 的 `contentText` / `subText` / `BigTextStyle` 承载 —— 这也是为什么文案层（`LiveActivityFormatter`）与通知层是分开的。

这段分支是整份实现里唯一一处“按 SDK 版本分流”，而且只跳过字段，不换实现、不换文案、不换通知 id。

## 九、验收方式

真机颜色为 ColorOS 16 的设备上：

1. 触发一次带工具调用的会话，确认状态栏出现胶囊
2. 点开胶囊，核对展开态是否包含轮数、工具数、模型、token 与后台职责
3. 停留观察十秒以上，确认计时秒数在递增而不是停住
4. 切到空闲，确认胶囊消失或退回普通通知
5. 用 `adb shell dumpsys notification --noredact | findstr operit` 查看这条通知的字段，核对 short critical text、progress style、promoted 标记与计时器状态

ColorOS 14 / 15 的设备上：确认常驻通知正文是 `第 N 轮 · 工具 M · 12s` 这一套文案，而不是退回旧的服务描述；确认没有异常重建导致的闪烁。

本项目约定默认不跑构建，以上均为真机手动验收。

## 十、涉及文件

- `app/src/main/java/com/ai/assistance/operit/api/chat/AIForegroundService.kt`
- `app/src/main/java/com/ai/assistance/operit/api/chat/ChatRuntimeHolder.kt`
- `app/src/main/java/com/ai/assistance/operit/services/liveactivity/LiveActivitySnapshot.kt`
- `app/src/main/java/com/ai/assistance/operit/services/liveactivity/FluidCloudPlatform.kt`
- `app/src/main/java/com/ai/assistance/operit/services/liveactivity/LiveActivityFormatter.kt`
- `app/src/main/java/com/ai/assistance/operit/services/liveactivity/LiveActivityNotifier.kt`
- `app/src/main/java/com/ai/assistance/operit/services/liveactivity/LiveActivityController.kt`
- `app/src/main/java/com/ai/assistance/operit/services/keepalive/PrivilegedKeepAliveController.kt`
- `app/src/main/java/com/ai/assistance/operit/services/keepalive/NetworkHoldGuard.kt`
- `app/src/main/res/values/strings.xml` 中的 `live_activity_*` 文案
- `app/src/main/res/drawable/ic_operit_capsule.xml` 通知小图标
- 调研结论见 [Operit 与 ColorOS 流体云](../research/operit_coloros_fluid_cloud.md)
