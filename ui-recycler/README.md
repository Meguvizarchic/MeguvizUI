# RecyclerView 可选适配

`meguviz-ui-recycler:1.2.0` 已发布到 Maven Central（纳入 `meguviz-bom:1.2.0`），源码构建通过 `-PenableRecycler=true` 启用。该模块依赖 `androidx.recyclerview:recyclerview:1.4.0`，核心模块 `ui-core` / `ui-widgets` 不引入 `RecyclerView`。

## 核心行为与约束

- **构造与快照策略**：`UiListAdapter` 要求提供后台 `Executor`、稳定 ID 提取器、`DiffUtil.ItemCallback` 与失败回调 `onDiffFailure`。
  - 模型包含可变字段时，传入 `snapshotItem` 函数，在主线程复制所有参与 ID 与 Diff 的字段。
  - 模型完全不可变（所有参与 ID 与 Diff 的字段均为 `val` 且不被修改）时，使用不带 `snapshotItem` 的构造器：每次 `submitList` 在主线程仅做一次整体列表数组拷贝，不再逐项回调。
- **后台 Diff 与双端零分配合并机制**：最多保留 1 个运行中的后台 Diff 任务与 1 个最新待办（latest-wins），不中断运行中的计算并丢弃过期结果。内部 `LatestWork` 通过双执行槽复用实现 owner 与 worker 线程队列双端 `0 B` 分配（不含列表快照数组）。ID 唯一性及非 `NO_ID` 校验在后台随 Diff 一并执行，校验失败时通过 `onDiffFailure` 报告并跳过应用（待办中被新列表覆盖的中间列表不做校验）。
- **绑定生命期与 `bindPartial` 载荷刷新**：完整绑定、回收与回收失败（`onFailedToRecycleView`）均推进 `ViewHolder` 的内部代际并回调 `onRebind` / `onRecycled`。对同 `itemId` 且 `payloads` 非空的局部刷新，直接调用 `bindPartial` 并跳过破坏性的 `onRebind(holder)`（保留该 holder 现有子绑定）；未覆写 `bindPartial`（或回退调用 `super.bindPartial`）时默认自动推进代次并执行 `onRebind` + `bindFull` 以兼容既有适配器。异步绑定结果回到主线程前须用按代次缓存的 `bindingToken(holder)` 核验是否仍有效，并在 `onRebind` 释放前一次的 `UiSession` 绑定。若重写 `bindPartial`，须能正确处理系统合并后的 `payloads` 且在回退完整绑定时恢复全部视图状态。
- **关闭顺序**：调用 `adapter.close()` 前必须先从 `RecyclerView` 解绑（`recyclerView.adapter = null`）；`close()` 会对仍绑定的 holder 执行 `onRebind`。
- **通道与拖拽边界**：列表突发提交采用覆盖最新值语义，不可将必须保留执行次数的业务操作放入列表提交；需要拖拽期同步原地 `notifyItemMoved` 的重排列表与强制后台异步 Diff 语义冲突，应保留原生 `RecyclerView.Adapter`。

参考性能基准数据见 [P2 性能验收基准](../docs/p2.md#性能验收基准)；具体业务列表的流畅度与内存占用仍需在目标设备上实测验证。
