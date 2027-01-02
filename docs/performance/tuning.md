# 性能调优

本文基于 MeguvizUI `1.2.3`（及 Maven Central `1.2.0` 基线）的公开 API 给出 P2 模块启用条件、调度器容量配置、跨线程投递与背压处理建议。

## 1. 何时启用 P2 模块

| 模块 | 适用场景 | 不适用 / 注意事项 | 证据类型 |
| --- | --- | --- | --- |
| `ui-recycler` | 长列表且存在高频突发更新；模型不可变或可提供 `snapshotItem`；接受 latest-wins 语义 | 小列表；需要保留每次列表提交语义；无后台 `Executor` 或无稳定 ID | 真机基准记录 + 业务实测 |
| `ui-text` | `API 28+`、长纯文本 `String` 标签（`>= minimumLength`）、非 `EditText` 且无 filters；**需显式 `enabled = true`** | `API 27`、短文本、富文本、可编辑文本框（这些路径自动回退普通 setter） | 真机基准记录 + 业务实测 |
| `ui-prewarm` | 页面首次切换帧的主线程构造耗时为瓶颈，且页面可拆分为有界单元在切换前预热 | 不可拆分的大块构造；单单元超出帧预算；首帧无卡顿 | 真机基准记录 + 业务实测 |
| `ui-frame-shared` | 同一主线程同时运行多个 `UiSession`（如多窗口/多页），需合并为 1 次平台回调 | 单会话场景**没有收益**；关闭须遵循「session 先、driver 后」 | 需业务多会话实测 |
| `ui-layouts` | 需要限制子控件上限的原生横向行语义 | 非性能导向模块，不改变 `LinearLayout` 测量过程 | 真机基准记录 |
| `ui-plan` | 配置驱动或模板化动态界面 | 静态页面直接用 DSL 即可 | 真机基准记录 |
| `ui-codegen` | 减少手写 `ComponentType` 与 `ViewFactory` 模板代码 | 非性能导向模块 | 真机基准记录 |

### 1.1 `ui-recycler`

入口：`ui-recycler/src/main/kotlin/io/github/jichuo1/meguviz/ui/recycler/UiListAdapter.kt`。
- **模型不可变（所有参与 `stableId` 与 `itemCallback` 的字段均为 `val`）**：使用不带 `snapshotItem` 的 4 参构造器，主线程每次提交只做一次整体数组拷贝。
- **模型包含可变字段**：必须提供 `snapshotItem` 逐项复制可变字段，避免后台 Diff 读写竞态。
- **双端零分配队列、空表/头尾裁剪 Diff 与 `bindPartial`（`1.2.3`）**：内部 `LatestWork` 采用双执行槽复用，突发提交下 owner 与 worker 线程队列分配均为 **`0 B`**；`UiListAdapter` 惰性解析主线程 `Handler`，并在后台 Diff 中对空表变化直发范围通知、对非空变更先裁剪首尾不变前缀/后缀（分页追加或前插可完全跳过 `DiffUtil`），缩小中段比对范围。对同 `itemId` 且 `payloads` 非空的局部刷新，直接进入 `bindPartial` 并跳过破坏性的 `onRebind(holder)`（未覆写默认推进代次并回退 `onRebind` + `bindFull`），同时按代次缓存 `bindingToken(holder)`。
- **适用边界**：不可把必须按次执行的业务操作放入列表提交；需要拖拽期同步原地 `notifyItemMoved` 的排序列表与强制异步 Diff 语义冲突，应保留原生 `RecyclerView.Adapter` 而不硬迁。`1.2.3` 新增 `onFailedToRecycleView` 自动清理未回收 holder；调用 `close()` 前仍须先从所有 `RecyclerView` 解绑。

### 1.2 `ui-text`

入口：`ui-text/src/main/kotlin/io/github/jichuo1/meguviz/ui/text/PrecomputedTextBinding.kt`。
- 默认 `enabled = false`；只有满足全部条件（`API 28+`、纯 `String`、长度 `>= minimumLength` 默认 `256`、非 `EditText`、无 `filters`）时才进入后台预计算。
- 不满足条件时 `submit()` 返回 `false` 并走普通 setter；字体/主题原地变化后须主动调用 `invalidate()`。
- **O(1) 失效与闭包复用（`1.2.3`）**：`invalidate()` 与 `close()` 不再调用全局 `scheduler.discardInvalid()` 扫描，改为由版本号在 drain 阶段以 O(1) 丢弃过期项，并在手动 `close()` 时通过 `session.onReleaseHandle(ref)` 即时摘除释放回调；状态通道复用缓存的校验/写入闭包并合并 `PrecomputedText.Params` 校验减少冗余克隆；惰性解析主线程 `Handler`，并在应用 `PrecomputedText` 时捕获 `TextView.setText` 偶发的 `IllegalArgumentException` 自动回退普通文本，避免调度器进入 `FAULTED`。内部 `LatestTextWork` 采用双槽复用（双端零分配）与原语 `Long` 版本号。预计算节省的是主线程测量与设置文本耗时，后台计算自身会让结果晚到约 1 ms 左右。

### 1.3 `ui-prewarm`

入口：`ui-prewarm/src/main/kotlin/io/github/jichuo1/meguviz/ui/prewarm/UiPrewarmer.kt`。
- `UiPrewarmer.attach(session, capacity = 4, maxUnitsPerWork = 32, maxUnitNanos = 2_000_000)` 复用会话调度器，每帧最多执行 1 个单元；`1.2.3` 起 `attach` / `attachYielding` 自动订阅 `session.onDetach`、`session.onResourcesChanged` 与 `session.onClose`，宿主不再需要在 detach 或本地资源刷新时手动同步（低内存 `onLowMemory()` 仍由宿主触发）。
- **让步分帧模式 `yielding` / `attachYielding`（`1.2.3` 新增）**：默认模式下单步超过 `maxUnitNanos` 会以 `PrewarmStop.OVER_BUDGET` 丢弃当前预热项（冷启动偶发耗时尖峰容易提前放弃）；改用 `UiPrewarmer.attachYielding(session, ...)` 或 `UiPrewarmer.yielding(...)` 后，超预算单步会让出到下一帧继续推进（若已完成则直接 `ready()`），且跳过过期项超时同样安全让渡至下一帧，同时继续受 `maxUnitsPerWork` 约束。
- **跳过已建/过期页面与 O(1) 状态自愈（`1.2.3`）**：使用 5 参 `PrewarmWork(isCurrent, isNeeded, step, ready, discard)` 把“是否仍需预热”（如 `{ !builtPages[index] }`）放进 `isNeeded`（仅在 `step()` 开始前检查，返回 `false` 直接以 `CANCELLED` 跳过并**同帧推进下一条目**），不要放进 `isCurrent` 导致 `step()` 完成后自判失效并报 `RESOURCE_CHANGED`。共享调度器从 `PAUSED`/`FAULTED` 恢复后调用 `checkScheduler()` 改用 O(1) 已清理操作数基线与 `pendingCommandCount > 0` 识别外部清空队列并自愈重挂（不再每帧执行全局 `discardInvalid()` 扫描）。提交返回 `PrewarmSubmission`（`Accepted` / `Closed` / `AtCapacity` / `SchedulerUnavailable`）。

### 1.4 `ui-frame-shared`

入口：`ui-frame-shared/src/main/kotlin/io/github/jichuo1/meguviz/ui/frames/SharedFrameDriver.kt`、`ChoreographerFrameSource.kt`。
- 待处理请求上限 `MAX_CLIENTS = 256`；必须先关闭各个 `UiSession`，最后再关闭 `SharedFrameDriver`。
- **直接共享 `MainVsyncHub`、公平轮转与空闲缩容（`1.2.3`）**：`ChoreographerFrameSource` 直接委托 `:ui-core` 的 `ChoreographerFrameDriver`，与同主线程的普通会话共用同一个 `MainVsyncHub`。当 `FrameBudget.estimated == false` 时，至少派发 1 个客户端后若距平台 deadline 不足 `1 ms` 预留尾，剩余客户端会按请求 ID 升序重新放回队头并将 `rotationCursor` 复位为 `0`，确保被延后的客户端在下一帧优先执行（仅在未截断且派发超过 1 个客户端时推进轮转起点）；超容量空闲缓冲经 8 帧低水位迟滞自动缩容。
- **聚合预算控制**：所有客户端共用同一个 `FrameBudget`，但每个 `UiScheduler` 各自扣减工作预算。在 `API 27–32` 无真实平台 deadline 时，N 个会话同帧聚合耗时上限为 `N × maxFrameWorkNanos`，会话越多越需调低单会话预算。

---

## 2. `UiScheduler` 参数与热路径调优

| 参数 | 默认值 | 含义与建议 |
| --- | --- | --- |
| `stateCapacity` | `256` | 按**不同状态槽数量**计数（含本帧未处理快照）；同槽覆盖不消耗额外槽位。建议按单帧峰值并发属性数留 `1.5–2×` 余量，不按提交次数扩大。 |
| `commandCapacity` | `256` | 按**命令操作项数量**计数（`submitBatch` 按展开后操作数计）；建议覆盖单帧峰值命令数，超限保持背压拒绝而非设成无限。 |
| `maxOperationsPerFrame` | `64` | 单帧最大执行项数；超出部分保留到下一帧继续处理。 |
| `maxFrameWorkNanos` | `2_000_000`（`2 ms`） | 固定帧工作时间上限；`API 33+` 在真实平台 deadline 下采用 64 位饱和差值自动取 `min(maxFrameWorkNanos, remaining - 1ms)`（预留 `1 ms` 尾部；连续 3 帧零剩余预算后第 4 帧强制放行 1 条防饥饿）。默认 `System::nanoTime` 下空队列跳过读钟，快步长（`< 16 µs` 且剩余 `> 256 µs`）自动采用保守步长采样（最高步长 `4`）降低时钟查询开销。 |

- **自适应内存回收与 VSync 合流（`1.2.3`）**：`UiScheduler` 在内部表/草稿数组超过容量 `64` 且连续 `64` 帧低载（`< 1/8` 或空载）时自动迟滞缩容回基线，并在 `pause()` / `close()` 时立即修剪空闲内存（含 `nextStateGroups` 与 `handoff*` 表缩容）；`ChoreographerFrameDriver` 仅为 `Looper.getMainLooper()` 保留双缓冲可复用的 `MainVsyncHub` 槽位（非主 `Looper` 空闲仍移除以防泄漏）。

> **零闭包提交要点**：
> - `PropertyBinding.submit(value)` 根据 `PropertySpec.coalescible` 选择通道——`plainText()` / `textColor()` / `visibility()` / `alpha()` / `enabled()` / `contentDescription()`（后三项 `1.2.3` `@JvmStatic`）走状态通道（受 `stateCapacity` 约束）并**自动走内部 `submitStateWithValue` 零闭包提交**（配合缓存单例 `Properties` 与列式 `StateTable` 1 槽 MRU，高频刷新应始终复用同一个 `PropertyBinding`，不要每帧手写 `scheduler.submitState(slot) { ... }`）；
> - `richText()` / `checked()` 走命令通道（受 `commandCapacity` 约束），保留每次调用。

---

## 3. 后台线程、窗口复用与跨线程提交边界

- 同步入口（`PropertyBinding.submit`、`submitState`、`submitStates`、`submitCommand`、`submitBatch`、`discardInvalid`、`pause` / `resume` / `recover` / `close`）均要求在 **Android 主线程**调用。
- **后台允许的入口**：
  - `UiSession.requestClose()`：向主线程投递异步关闭请求。
  - `UiSession.submitStateAsync` / `submitCommandAsync`：后台写入有界列式 handoff，同一热槽原地折叠，一次主线程派发合并整批更新（稳态 `40 B/轮`，`1.2.3` 补齐派发失败搭车补投）；其核心收益是将 N 次 `Handler.post` 压成 1 次跨线程派发。
- **与 `MeguvizAndroid` 窗口协同**：完整 UI 会话用 `AndroidUiBinding.open(window, root)`（`1.2.3` `@JvmStatic`，复用 `window.dispatcher()` 消除重复主 `Handler`）；已有 `WindowSession` 但仅需独立 `UiScheduler` 时改用 `AndroidUiBinding.openFrameDriver(window, root)`（`1.2.3` `@JvmStatic`），不要另建孤立的 `ChoreographerFrameDriver`。
- `UiListAdapter` 与 `PrecomputedTextBinding` 的 `background: Executor` 必须真正运行在非主线程，否则内部断言会拒绝并关闭控制器。

---

## 4. 背压、批量提交与常见误用速查

- 调度器拒绝时返回 `SubmitResult.Rejected(reason)`（`PAUSED`、`FAULTED`、`CLOSED`、`STATE_CAPACITY`、`COMMAND_CAPACITY`、`EMPTY_BATCH`），调用方须按原因处理退避、节流或状态恢复。
- `UiScheduler.submitStates(updates: List<StateUpdate>)` 适合把同一语义集合的多个槽位更新合并为一次 owner 校验、一次帧请求与批内按槽去重；超出 `stateCapacity` 时保留已入队的前序条目。需要跨属性的严格先后执行顺序时，改用 `submitBatch`。

| 常见低效或易出错写法 | 推荐快路径写法 | 原因 |
| --- | --- | --- |
| 高频手写 `scheduler.submitState(slot) { view.text = v }` | 一次 `ref.bind(Properties.plainText()/alpha()/enabled()/...)` + 反复 `binding.submit(v)` | 命中 `submitStateWithValue` 零闭包快路径，避免每帧分配闭包 |
| 后台循环 `handler.post { binding.submit(v) }` | `session.submitStateAsync(slot, token::isCurrent) { ... }` | N 次更新折叠为 1 次主线程派发与合并 |
| `WindowSession` 页面另建 `UiScheduler(ChoreographerFrameDriver())` | `AndroidUiBinding.openFrameDriver(window, root)`（`1.2.3`） | 复用窗口帧通道并自动跟踪 attach/detach |
| `PrewarmWork.isCurrent` 里判 `!built` 或冷启动因首步超 2 ms 被反复放弃 | 5 参 `PrewarmWork(isCurrent, isNeeded = { !built }, ...)` + `UiPrewarmer.attachYielding(session)`（`1.2.3`） | 跳过已建项不耗帧，超单步预算让步下一帧而非中止 |
| 逐节点循环调用 `ViewRestoration.register` 遍历整棵树 | `ViewRestoration.registerAll(entries, root)`（`1.2.3`） | 单次扫描已占用原生 ID，避免 O(N²) 树遍历且失败原子回滚 |
| 用 `WeakHashMap<View, Binding>` 缓存绑定/桥接句柄 | 由 `UiSession` / `session.onRelease(ref)` 托管 | Binding 间接强引用 View，放入 `WeakHashMap` 会造成内存泄漏 |

---

## 5. 适用范围与验证说明

- **主机探针结果（`host 已验证`）**：JDK `17` 静默探针数据见 [构建、验证与贡献](../development.md) 与 [测量方法](measurement.md)，用于验证 JVM 分配变化与调度语义。
- **设备实测参考（`基准记录`）**：[P2 可选能力](../p2.md) 中的实测数据基于 PMA110（Android 17 / API 37）无 R8 的分离层级基准测得，仅供模块边界参考。
- 参数调优建议应在目标工程真实设备上开启 R8 后按 [测量方法](measurement.md) 重新采样验证。
