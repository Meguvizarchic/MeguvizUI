# 调度器、帧驱动与背压

本文介绍 `UiScheduler` 的容量控制、入队语义、帧预算与跨线程提交机制。**单库即可使用**：调度器位于 `ui-core`，不依赖任何桥接模块。

## 两个基础角色

```kotlin
// 唯一且不可替换的帧驱动；方法在所属 owner 线程执行
interface UiFrameDriver {
    val owner: String
    fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket
}

fun interface FrameTicket { fun cancel() }
```

`requestFrame` 必须**异步**投递一次帧机会，不能在调用栈内同步调用 `callback`；同步回调会让调度器进入 `FAULTED`。源码：`ui-core/.../scheduler/UiFrameDriver.kt`。

默认平台驱动为 `ChoreographerFrameDriver`（`owner = "android.choreographer"`）：
- API `33+` 使用 `Choreographer.postVsyncCallback`，在回调中**立即复制** `frameTimeNanos` 与 `preferredFrameTimeline.deadlineNanos`，生成 `FrameBudget(deadlineNanos = ..., estimated = false)`。
- API `<= 32` 使用 `postFrameCallback`，生成 `deadlineNanos = null`、`estimated = true`，调度器仅使用固定工作预算。
- **主线程 `Looper` 共享 VSync Hub（`1.2.3`）**：同一线程上的多个 `ChoreographerFrameDriver`（以及直接委托它的 `ChoreographerFrameSource`）合并为单次平台 VSync 注册。`MainVsyncHub` 仅为 `Looper.getMainLooper()` 保留双缓冲可复用槽位（空闲、取消或投递后清空订阅引用并修剪超 16 槽数组，单客户端零额外快照分配）；非主线程 `Looper` 在空闲或取消时立即从表移除，防止退出后的 `HandlerThread` 滞留。

`FrameBudget` 是纯数据对象，不持有任何平台回调引用：

```kotlin
data class FrameBudget(
    val frameTimeNanos: Long,
    val deadlineNanos: Long? = null,
    val estimated: Boolean = true,
    val source: String = "unknown",
)
```

构造约束：`estimated = false` 时必须提供非空 `deadlineNanos`，否则立即抛出 `IllegalArgumentException`。

`1.2.3` 新增公开接口 `FrameWorkReporter { fun lastFrameWorkCount(): Int }`：`UiScheduler` 的内部帧回调实现该接口，使 `AndroidWindowFrameDriver` 等上游桥接能零分配读取当帧实际处理操作数。

## `UiScheduler` 构造参数

```kotlin
class UiScheduler(
    driver: UiFrameDriver,
    private val assertOwner: () -> Unit,
    val stateCapacity: Int = 256,
    val commandCapacity: Int = 256,
    val maxOperationsPerFrame: Int = 64,
    val maxFrameWorkNanos: Long = 2_000_000,
    private val nanoTime: () -> Long = System::nanoTime,
    private val dispatcher: OwnerThreadDispatcher? = null,
) : AutoCloseable

fun interface OwnerThreadDispatcher {
    fun post(callback: Runnable): Boolean
}
```

调度器同时保留了不含 `dispatcher` 的 **7 参次级构造器**（内部以 `dispatcher = null` 委托，并带有完全相同的默认值），确保以 `1.0.0` 编译的旧调用方可以直接链接运行。

当 `dispatcher` 为 `null` 时，异步提交入口（`submitStateAsync` / `submitCommandAsync`）一律返回 `Rejected(CLOSED)`；`UiSession` 默认按主 Looper 共享缓存派发器，在 `1.2.3` 中也支持 3 参构造 `UiSession(environment, driver, ownerDispatcher)` 让宿主（如 `AndroidUiBinding`）直接复用上游派发器、避免重复创建主 `Handler`。

**首选方式**：常规展示属性应优先一次绑定后反复调用 `PropertyBinding.submit(value)`——当 `spec.coalescible = true` 时，绑定内部会复用校验与写入闭包并走引擎内部的 `submitStateWithValue` 零闭包提交，避免每帧手写 `session.scheduler.submitState(slot) { ... }` 分配闭包。只有非属性命令、一次性操作或跨节点协调才需要直接调用 `session.scheduler`。

## 提交入口

```kotlin
fun submitState(slot: Any, isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult
fun submitStates(updates: List<StateUpdate>): SubmitResult
fun submitCommand(isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult
fun submitBatch(operations: List<ScheduledOperation>): SubmitResult
fun submitBatch(vararg operations: ScheduledOperation): SubmitResult
```

配套类型（均在 `io.github.jichuo1.meguviz.ui.scheduler` 包下）：

```kotlin
data class StateSlot(val binding: Any, val property: Any)
class StateUpdate(val slot: Any, val isValid: () -> Boolean = { true }, val action: () -> Unit)
class ScheduledOperation(
    val label: String = "operation",
    val isValid: () -> Boolean = { true },
    val action: () -> Unit,
)
```

### 状态通道 vs 命令通道

- **状态通道**（`PropertyBinding.submit`、`submitState` / `submitStates`）：按 `slot` 合并，尚未执行时同槽后值直接覆盖前值，满容量时允许覆盖既有槽位，仅拒绝未排队的新槽。返回 `Coalesced` 表示命中既有槽，`Accepted` 表示有新槽入队。
- **命令通道**（`submitCommand` / `submitBatch`）：按 FIFO 保留全部调用次数。批次整体入队或整体拒绝，批内保持相对顺序，但**不是事务**，出错前已执行的副作用不会回滚。

两个通道之间不存在提交时刻的全局先后顺序；需要跨状态与命令的严格先后顺序时使用 `submitBatch`。

### `submitStates`：同语义集合更新

```kotlin
val slotTitle = StateSlot(titleRef, "text")
val slotButton = StateSlot(buttonRef, "text")
val result = session.scheduler.submitStates(
    listOf(
        StateUpdate(slotTitle) { titleRef.get().text = "A" },
        StateUpdate(slotButton) { buttonRef.get().text = "B" },
    ),
)
```

行为规则：执行一次 owner 线程检查和一次帧请求，在批内按 `slot` 去重（同槽最后一条生效）；逐条检查与顺序调用 `submitState` 等价，遇到 `STATE_CAPACITY` 时前序已入队条目保留在队列中。

`submitBatch(vararg operations: ScheduledOperation)` 与 `List` 重载具有相同的入队与数组快照拷贝语义。

### 跨线程提交（异步入口）

后台线程不应频繁自行调用 `Handler.post { submitState(...) }`，否则 N 次更新会产生 N 次主线程派发开销。改用异步入口后，N 次后台更新只产生 **1 次 owner 派发 + 1 次帧内合并**：

```kotlin
fun submitStateAsync(slot: Any, isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult
fun submitCommandAsync(isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult
```

`UiSession` 也暴露了同名方法（`uiSession.submitStateAsync(...)` / `submitCommandAsync(...)`）：

- **非阻塞写入**：后台线程仅加锁写入有界 handoff 缓存并立即返回，同槽状态在 handoff 阶段就已完成原地折叠合并。
- **有界容量**：handoff 上限与 `stateCapacity` / `commandCapacity` 相同，超限拒绝与同步入口一致。
- **帧开头合并**：`drain()` 起始将暂存更新并入本帧队列（`mergeHandoff`）；若当前主线程队列暂满，剩余被接受项继续留在 handoff 等待后续帧空位，不会静默丢失。
- **线程归属安全**：`isValid` 与 `action` 始终只在 owner 主线程运行，后台不触碰 `View`。
- **派发拒绝一致性、搭车补投与乱序回滚保护（`1.2.3`）**：若派发器拒绝本次投递或 `post` 抛错，调度器回滚未被 owner 取走的当前条目（多线程乱序拒投时通过稀疏放弃版本表精确回滚，不误删同槽先序已接受条目）；若并发生产者已搭车向同一 handoff 写入其他条目，回滚时会尝试补投一次派发，防止其他已被接受的更新滞留。若 owner 在此期间已将当前条目并入队列执行，则返回原本的 `Accepted` / `Coalesced`，确保返回值与实际执行对齐。当派发器恢复后，异步入口自动重新可用；若需要保证极端退出场景下的必达性，请采用同步入口或业务侧可靠队列。

> **内部数据结构与成本说明（`1.2.3`）**：`UiScheduler` 采用紧凑插入序平坦列式表 `StateTable`（冷数组按需惰性分配、配 1 槽 MRU 身份缓存加速同槽合并）、强类型 `CommandQueue`（消除 `TypeIntrinsics` 校验）与原语 `IntArray` 分组环。在稳态下 256 槽完整排空与异步合并的调度器自身分配仅 `0–40 B`（见 [构建、验证与贡献](../development.md) 中的 `SchedulerProbeV2` 静默探针数据）；跨线程入口的核心收益是将 N 次 `Handler.post` 压为 1 次派发。

### `StateSlot` 与公平轮转

```kotlin
data class StateSlot(val binding: Any, val property: Any)
```

相同 `binding` 的状态槽自动归为同一组；同一帧内各活跃组通过原语 `IntArray` 环按轮转顺序依次消费，避免单个拥有大量属性的控件挤占其余控件的更新机会。传入普通 `Any` 作为 `slot` 时，每个键自身独立成为一个分组；任何 `slot` 在排队期间必须保持稳定的 `equals` / `hashCode` 语义。

## 容量与背压拒绝

```kotlin
enum class SchedulerState { ACTIVE, PAUSED, FAULTED, CLOSED }
enum class RejectionReason { PAUSED, FAULTED, CLOSED, STATE_CAPACITY, COMMAND_CAPACITY, EMPTY_BATCH }

sealed class SubmitResult {
    data object Accepted : SubmitResult()
    data object Coalesced : SubmitResult()
    data class Rejected(val reason: RejectionReason) : SubmitResult()
}
```

- 状态容量按**不同槽位数量**计数（含当前帧尚未处理的快照），命令容量按**操作项数量**计数（批次按展开后项数计）。
- 调度器处于 `PAUSED`、`FAULTED` 或 `CLOSED` 时拒绝全部新提交；空集合 / 空批次返回 `EMPTY_BATCH`。
- **背压原则**：队列有界是有意设计，不要把容量设为无限来掩盖更新过载。调用方应检查 `SubmitResult`，根据 `reason` 决定丢弃、节流或重建。

## 帧内 `drain` 与工作预算

每帧回调触发时，调度器先冻结本帧快照（帧回调执行过程中新提交的更新将在下一帧处理），受以下边界控制：

- 单帧最多执行 `maxOperationsPerFrame`（默认 `64`）个操作；
- 状态队列与命令队列同时非空时通过 `preferState` 交替执行；
- 单调时间预算、64 位饱和防溢出与连续零预算保护（`1.2.3`）：
  - `estimated = false`（平台给出真实 deadline）：采用 64 位饱和差值 `saturatingRemainingNanos(deadline, started)` 防止极端时间戳有符号溢出，取 `min(maxFrameWorkNanos, remaining - 1_000_000)`，为 traversal/draw 预留 `1 ms` 尾部；单帧 `remaining <= 1 ms` 时仍保持退让，但若连续 3 帧剩余预算归零导致未能推进任何工作，第 4 帧会强制放行 1 条操作并清零计数，防止队列长期饥饿；
  - `estimated = true`（deadline 未知或估计）：仅采用 `maxFrameWorkNanos`（默认 `2 ms`）。
- **系统时钟保守步长采样（`1.2.3`）**：当使用默认 `System::nanoTime` 时（覆盖全部帧路径，包括 API < 33 无真实 deadline 帧），空队列直接跳过冗余读钟；执行期间若单步耗时 `< 16 µs` 且剩余预算 `> 256 µs`，时钟采样步长会保守递增（最高 `4` 个操作采样一次 `System.nanoTime()`）；一旦出现慢操作或剩余预算逼近 `256 µs`，步长立刻回退为 `1`（逐操作采样）。注入自定义 `nanoTime` 时始终逐操作采样。

时间预算在操作边界检查，不中断单个执行中的 setter。每个操作运行前即时复核 `isValid`；无效条目直接释放（计入 `staleOperations`）。若校验器或 `action` 抛出异常，调度器记录 `SchedulerFailure`，切入 `FAULTED` 并清空待处理队列（`Error` 会继续向上抛出）。

## 暂停、恢复、清理、空闲缩容与关闭

```kotlin
fun pause(clearPending: Boolean = true)   // detach 默认清空队列；clearPending = false 时保留
fun resume()                              // 仅从 PAUSED 恢复为 ACTIVE
fun recover()                             // 仅从 FAULTED 恢复；不重试此前失败的操作
fun discardInvalid()                      // 移除并释放已失效的待处理项，不执行 action
override fun close()
```

- `recover()` 要求调用方先手动核对或重建真实的 `View` 与业务状态。
- `discardInvalid()` 在 `rebind`、节点释放与绑定关闭后触发，清理失效闭包并释放占用容量。
- **64 帧迟滞缩容与 `pause()` 空闲内存释放（`1.2.3`）**：当内部状态表、命令队列、分组索引、临时草稿数组或 `handoff*` 表扩容超过阈值后，若连续 `64` 帧处于空载或低负载（占用低于当前容量的 `1/8`），调度器自动将其缩容回基线，避免峰值后长期滞留大数组；调用 `pause()` 或 `close()` 时也会立即执行空闲内存修剪（同步缩容 `nextStateGroups` 与 `handoff*` 表）。
- `close()` 置为 `CLOSED`、取消待处理帧票据并释放全部队列引用，不抢占已经进入的用户回调。

## 可观测性

`UiScheduler` 提供只读状态与统计计数：
- `state: SchedulerState`、`failure: SchedulerFailure?`、`cancellationFailure: String?`
- `pendingStateCount: Int`、`pendingCommandCount: Int`、`driverOwner: String`
- `counters: SchedulerCounters`（包含 `acceptedSubmissions`、`coalescedStates`、`appliedOperations`、`staleOperations`、`releasedOperations`、`rejectedSubmissions`、`requestedFrames`、`drainedFrames`）

`failure` 仅保留异常类名与消息文本，不长期持有 `Throwable` 或外部对象引用。

## 来源

- `ui-core/src/main/kotlin/io/github/jichuo1/meguviz/ui/scheduler/UiScheduler.kt`
- `ui-core/src/main/kotlin/io/github/jichuo1/meguviz/ui/scheduler/UiFrameDriver.kt`
- `ui-core/src/main/kotlin/io/github/jichuo1/meguviz/ui/scheduler/ChoreographerFrameDriver.kt`
- `ui-core/src/main/kotlin/io/github/jichuo1/meguviz/ui/scheduler/StateUpdate.kt`
- [核心合同](../contracts.md) · [构建、验证与贡献](../development.md)
