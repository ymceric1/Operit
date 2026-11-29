---
For_Agent: 本文件是调研记录，结论以源码为准，未验证项保留原样标注
---

# Operit 与 ColorOS 流体云：能不能上胶囊

## 计划清单

- [x] 核实 Operit 的应用身份与构建参数
- [x] 核实前台服务的运行时结构：`AIForegroundService` 持有 `ChatRuntimeHolder`，Holder 内两套 `ChatServiceCore`
- [x] 核实常驻通知的 id、channel 与重要性
- [x] 核实 Holder 对外暴露的统计流
- [x] 核实 Shell 执行器的权限层级与探测顺序
- [x] 梳理 Android 16 实时活动的四个 API 与配套权限
- [x] 确认 ColorOS 14 / 15 与 ColorOS 16 在流体云上的分界
- [ ] 真机确认 ColorOS 14 / 15 对普通常驻通知的处理，见“未验证清单”
- [ ] 确认 OPPO 开放平台白名单的实际申请入口与门槛，见“未验证清单”

---

## 一、Operit 是什么

Operit 是跑在 Android 上的开源 AI Agent，Github 仓库 `AAswordman/Operit`，Kotlin 加 Jetpack Compose，协议 LGPL-3.0，根目录 `LICENSE` 为 GNU Lesser General Public License 全文。它不是语音助手外壳，而是把“模型 + 工具调用 + Shell + 文件系统”打包进一个可长期驻留前台的智能体宿主，聊天只是它的一种界面。

构建参数来自 `app/build.gradle.kts`，与本文件写作时的源码一致：

| 项 | 值 | 位置 |
| --- | --- | --- |
| versionName | `1.12.2+2` | 第 401 行 |
| versionCode | 53 | 第 400 行 |
| compileSdk | 36 | 第 361 行 |
| targetSdk | 36（原始为 34，本次改动已提升，见架构文档） | 第 400 行 |
| minSdk | 26 | 第 398 行 |

`compileSdk 36` 说明工具链已经能编译 Android 16 的 API。原始源码的 `targetSdk` 是 34，系统会按 Android 14 的行为对待这个应用，因此实时活动不会被提升；本次改动把它提升到 36，代价是同时接受 Android 16 的行为变更（edge-to-edge 强制等）。

### 1.1 运行时结构

聊天执行不挂在 `Activity` 或 `ViewModel` 上，而在前台服务里：

```
app/src/main/java/com/ai/assistance/operit/
	api/chat/
		AIForegroundService.kt      前台服务，通知与保活职责
		ChatRuntimeHolder.kt         Runtime 宿主，单例
		ChatRuntimeSlot.kt           MAIN / FLOATING 槽位
	services/
		ChatServiceCore.kt           单个 Session 的运行时
		core/
			ChatHistoryDelegate.kt
			MessageProcessingDelegate.kt
			MessageCoordinationDelegate.kt
```

`AIForegroundService` 通过 `chatRuntimeHolder by lazy { ChatRuntimeHolder.getInstance(applicationContext) }` 拿到宿主，宿主在 `init` 里为 `ChatRuntimeSlot.values()` 逐个建立 `ChatServiceCore`，`MAIN` 使用 `ChatSelectionMode.FOLLOW_GLOBAL`，`FLOATING` 使用 `LOCAL_ONLY`。也就是说有两个 Core、一套生命周期，这与 `architecture/chat_runtime_foreground_service_plan.md` 规划的结构一致。

服务本身不执行推理，它存在的意义是提升进程优先级并维持一条常驻通知。`onCreate` 里 `ForegroundServiceCompat.startForeground` 以前台类型 `dataSync` 起步，外部 HTTP 启用时追加 `specialUse`，唤醒监听需要麦克风时再提升为 `microphone`。

### 1.2 常驻通知

- 通知 id 固定为 `1`，常量名 `NOTIFICATION_ID`
- channel 固定为 `AI_SERVICE_CHANNEL`，`IMPORTANCE_LOW`，描述取自 `R.string.service_keep_background`
- 通知常驻，`setOngoing(true)`，动作区包含语音悬浮窗、唤醒开关、退出，AI 忙时追加“停止”

回复完成提醒走另一条线：`REPLY_NOTIFICATION_ID = 2001`，channel 前缀 `AI_REPLY_COMPLETE_CHANNEL`，按声音与震动组合派生四个 channel。它与常驻通知互不影响，也不参与流体云。

### 1.3 已有的统计流

`ChatRuntimeHolder` 早就为通知准备好了两个聚合值：

- `activeConversationCount`：两个 Core 的 `activeStreamingChatIds` 并集大小
- `currentSessionToolCount`：两个 Core 中活跃 chat 的 `currentTurnToolInvocationCountByChatId` 之和

`AIForegroundService.observeChatRuntimeStats()` 把两者 `combine` 起来，任一变化就重建通知。这是本次流体云改造最省力的起点：数据已经在流，缺的只是“怎么显示”和“显示得够不够快”。

每个 Core 还能提供更细的切片：`inputProcessingStateByChatId`、`currentTurnToolInvocationCountByChatId`、`currentTurnRoundCountByChatId`，以及 `cumulativeOutputTokensFlow` 与 `contextLength`。设计文档里的轮数与 token 就是从这些流里取的。

### 1.4 Shell 权限层级

`ShellExecutorFactory.getHighestAvailableExecutor()` 按 `ROOT → ADMIN → DEBUGGER → ACCESSIBILITY → STANDARD` 依次试探，返回第一个 `isAvailable()` 且 `hasPermission().granted` 的执行器。权限枚举在 `AndroidPermissionLevel`，声明顺序是 `STANDARD / ACCESSIBILITY / DEBUGGER / ADMIN / ROOT`，代码里用 `ordinal` 比较强弱。

| 层级 | 执行器 | 能力来源 |
| --- | --- | --- |
| STANDARD | `StandardShellExecutor` | 应用自身 uid |
| ACCESSIBILITY | `AccessibilityShellExecutor` | 无障碍服务 |
| DEBUGGER | `DebuggerShellExecutor` | Shizuku，`moe.shizuku.server.IShizukuService`，以 shell 身份执行 |
| ADMIN | `AdminShellExecutor` | 设备管理员 |
| ROOT | `RootShellExecutor` | su |

DEBUGGER 一档在源码里明确是 Shizuku 通道。以 shell uid 2000 执行属于 Shizuku 的既定语义，源码中没有硬编码 `2000` 这个字面量，这一点按“依据 Shizuku 设计”理解，而不是按“源码写死”理解。

---

## 二、ColorOS 流体云是什么

流体云是 OPPO、一加、realme 在 ColorOS 上的实时状态形态：状态栏左侧出现一枚胶囊，点开是卡片，卡片里放进度、阶段、计时。它对应 iOS 灵动岛的位置与心智。

版本分界大致是这样：

- ColorOS 14 / 15：流体云只对系统应用与 OPPO 白名单应用开放。第三方应用即便发了常驻通知，也只能拿到普通通知，胶囊由系统自行决定是否借用
- ColorOS 16：基线是 Android 16，直接消费 Android 16 的标准实时活动，也就是 promoted ongoing notification。此时第三方应用不再依赖厂商私有协议，走 AOSP 的公开 API 即可

这个分界解释了为什么 Operit 的改造应该“只做 Android 16 的标准路径，旧版本只保证通知本身好看”，而不是去逆向 ColorOS 的私有广播。

---

## 三、Android 16 的技术边界

Android 16 把“实时活动”做成了通知的子能力，共四个 API 加一条权限：

1. `Notification.ProgressStyle`
   通知样式，承载进度值、分段进度与进度点。可用的 setter 只有 `setStyledByProgress(boolean)`、`setProgressIndeterminate(boolean)`、`setProgress(int)`、`setProgressPoints(List<Point>)`、`setProgressSegments(List<Segment>)`、`setProgressTrackerIcon(Icon)`；**没有**主副标签或状态文案接口，卡片上的文字仍由 builder 的 `setContentTitle` / `setContentText` / `setSubText` / `BigTextStyle` 提供。
2. `Notification.Builder#setShortCriticalText`
   状态栏胶囊里的短文本。它决定胶囊显示什么字，长度超限会被系统截断。
3. `Notification.Builder#setFlag(int, boolean)` + `Notification.FLAG_PROMOTED_ONGOING`
   把这条常驻通知标记为可提升的实时活动。注意 `setFlag` 是两个参数（mask + value），不是 `requestPromotedOngoing(boolean)` 这种写法。
4. `NotificationManager#canPostPromotedNotifications()`
   查询当前应用此刻能否发布 promoted 通知。系统开关、用户设置、厂商策略都会影响结果。

（`Notification#hasPromotableCharacteristics()` 可用于构建后自检，日志里能直接看出这条通知是否具备被提升的特征。）

配套权限是 `android.permission.POST_PROMOTED_NOTIFICATIONS`，需要在 manifest 声明。它属于普通权限，声明即授予，但“授予”不等于“一定被提升”。

提升还有一条硬门槛：应用的 `targetSdk` 必须是 36。系统据此判断应用是否已经适配 Android 16 的通知行为变更。目标版本低于 36 时，即使置了 `FLAG_PROMOTED_ONGOING`，通知也不会进入实时活动通道。

四条边界合起来是一句话：能不能上胶囊，由 targetSdk、权限、`canPostPromotedNotifications()`、系统当时的心情共同决定，应用侧只能把材料备齐。

---

## 四、Operit 现状与这四件事的距离

| 条件 | 现状 | 结论 |
| --- | --- | --- |
| `compileSdk 36` | 满足 | 可以写 API 36 代码 |
| `targetSdk 36` | 当前 34 | 不满足，提升不会生效 |
| manifest 声明 `POST_PROMOTED_NOTIFICATIONS` | 未声明 | 不满足 |
| channel 重要性 | `IMPORTANCE_LOW` | 待真机确认是否影响胶囊展示 |
| 常驻通知 | 已有，id=1，单一路径 | 满足“有东西可提升” |

因此本次实现把 API 36 字段写进同一条通知构建路径，但在当前 `targetSdk 34` 的构建上，这些字段只是被系统忽略，用户看到的仍是普通常驻通知。要真正看到胶囊，必须把 `targetSdk` 提到 36 并补权限声明，这属于发布级别的行为变更，需要单独评审，不在本次代码范围内。

---

## 五、未验证清单

以下内容没有拿到确证，写作时不做推测，实施前需要真机或官方渠道确认：

- OPPO 开放平台针对流体云 / 实况通知的白名单申请入口、资质要求与审核周期。没有可引用的官方链接，不编造
- ColorOS 14 / 15 是否会为第三方普通常驻通知在流体云里生成条目。社区说法互相矛盾，需真机对比
- ColorOS 16 上 `FLAG_PROMOTED_ONGOING` 在 `IMPORTANCE_LOW` channel 上的实际表现，以及胶囊与通知中心卡片的字段映射
- ColorOS 16 各机型对 `setShortCriticalText` 的长度截断策略
- 一加与 realme 的 ROM 对同一 API 的行为是否与 OPPO 主品牌一致

---

## 六、结论

Operit 已经具备上胶囊的全部素材：稳定的前台服务、固定的通知 id 与 channel、现成的会话与工具统计流、可用的高权限 Shell 通道。缺的是两件事，一件在代码里，即把通知构建收敛成单一实时活动路径；一件在构建配置里，即 `targetSdk` 与权限声明。

前者本次做完，后者留作发布决策。旧系统上仍然只有一条通知构建路径，只跳过 API 36 专有字段，不做第二套实现。
