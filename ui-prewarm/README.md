# 按需预热

`meguviz-ui-prewarm:1.2.0` 已发布到 Maven Central（纳入 `meguviz-bom:1.2.0`），源码构建通过 `-PenablePrewarm=true` 启用。

`UiPrewarmer` 需由调用方通过 `UiPrewarmer.attach(session)` 或 `UiPrewarmer.attachYielding(session)` 显式装配，它复用已有 `UiScheduler`，每帧最多执行一个主线程工作单元，并受队列容量（默认 `4`）、单项步数上限（默认 `32`）和单单元耗时阈值（默认 `2ms`）约束。单单元超时只能在单元返回后检测并停止后续工作（让步模式下让出至下一帧继续推进），不能抢占正在执行的构造器。

## 使用规则

- 任务通过 `PrewarmWork.isCurrent` 校验资源、主题与目标有效性（在 `step` 前后均会检查，失效触发 `RESOURCE_CHANGED`）；5 参构造新增 `isNeeded` 预判谓词（例如 `{ !builtPages[index] }`，**仅在 `step()` 开始前检查**），返回 `false` 时不调用 `step()`、直接以 `PrewarmStop.CANCELLED` 释放并在同帧推进下一条目（保留 4 参兼容构造）。`attach` / `attachYielding` 自动订阅 `session.onDetach`、`session.onResourcesChanged` 与 `session.onClose`（`close()` 时退订），宿主仍须在低内存时调用 `onLowMemory()`。
- 当共享 `UiScheduler` 因其他操作进入 `PAUSED` 或 `FAULTED` 时，调用 `checkScheduler()` 清理待预热任务；调度器清空命令队列后恢复为 `ACTIVE` 时，`checkScheduler()` 以 O(1) 已清理操作数基线（不执行每帧全局 `discardInvalid()` 扫描）与 `pendingCommandCount > 0` 准确识别队列清空并自愈重挂剩余任务。`runUnit()` 在标准与让步模式下跳过过期项若超过 `maxUnitNanos` 均安全让渡至下一帧。
- `PrewarmWork.discard` 必须释放未完成任务的全部暂存引用，`ready` 负责接收预热完成的所有权；提交被拒绝时所有权仍归调用方。当用户打开未预热完毕的页面时，应用应先调用 `cancel()` 再在前台按正常路径构建。
- 原生 `View` 的构造只能在 owner 主线程执行，后台仅可准备纯数据模型。

启用前应结合目标页面的首次切换尾延迟、CPU 占用与内存峰值实测评估收益，参见 [P2 可选能力](../docs/p2.md)。
