# 文本预计算可选适配

`meguviz-ui-text:1.2.0` 已发布到 Maven Central（纳入 `meguviz-bom:1.2.0`），源码构建通过 `-PenableText=true` 启用。它仅依赖 Android SDK 与 `ui-core`。

## 工作机制与边界

- **显式开启与回退规则**：`PrecomputedTextBinding` 独占所属节点的 `"text"` 属性槽，需传入真正的后台异步 `Executor`。默认 `enabled = false`；仅当显式开启、系统为 `API 28+`、输入为纯 `String`、长度不小于 `minimumLength`（默认 `256`）、且目标控件不是 `EditText` 也不含 `filters`（兼容定制控件返回 null `filters`）时，才会在后台调用 `PrecomputedText.create`。其余情况自动回退普通 setter（富文本会拷贝为 `SpannedString`，span 内部对象仍由调用方保持不可变）。
- **零分配队列、O(1) 无效化与参数漂移回退**：内部 `LatestTextWork` 采用双执行槽复用实现双端零分配，提交版本采用原语 `Long` 并复用状态提交闭包（拒投时回滚版本）。每次提交记录 `PrecomputedText.Params`、`Configuration`、屏幕密度、资源 token 与绑定代际；`finish()` 阶段合并配置预检与参数复用，避免帧应用时冗余克隆 `textMetricsParams`。结果回到主线程写入前若布局方向（如 RTL）解析完毕导致参数变化，会使用最新参数重新计算最多 `2` 次，仍不一致、重试耗尽或 `TextView.setText` 抛 `IllegalArgumentException` 时改用普通 setter 写入文本，确保内容不会为空。
- **外部失效与关闭**：外部动态修改字体或主题后应先调用 `invalidate()` 或触发上游外部资源源失效。`invalidate()` 与 `close()` 不再触发全局 `scheduler.discardInvalid()` 扫描，改为以 O(1) 递增版本号并在 drain 时丢弃过期项；手动 `close()` 通过 `session.onReleaseHandle(ref)` 即时摘除节点释放回调，`rebind` 或节点释放同样自动释放 `"text"` 属性槽。
- **通道差异**：纯文本更新走可合并状态通道，带 span 或编辑控件走命令通道；混用时应由调用方控制顺序。

参考性能基准数据见 [P2 性能验收基准](../docs/p2.md#性能验收基准)。
