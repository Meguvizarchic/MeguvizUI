# MeguvizUI API 语义

本文说明 MeguvizUI `1.2.3`（当前仓库版本）及已发布的 Maven Central `1.2.0` 基线的核心 API 语义与约束边界。公开 JVM 签名快照保存在 [api/public-api.txt](../api/public-api.txt)，正负编译用例见 [integration/compile-fixtures](../integration/compile-fixtures)。

## 构造与引用

`CreationEnvironment` 保留调用方的实际 themed `Context` 和资源归属，不替换为 `applicationContext`。Framework 工厂使用明确构造器，AppCompat / XML 示例使用各自 `LayoutInflater`，定制控件应传入应用专属工厂。`UiSession` 默认按主 Looper 共享派发器；`1.2.3` 另提供 3 参构造 `UiSession(environment, driver, ownerDispatcher)` 供桥接层直接复用上游派发器。

`UiSession.mount(parent, policy, key, component, params, factory, configure)` 先占用父命名域中的 key，再执行构造、配置、挂载和登记引用。重复 key 在构造前即被拒绝；在 `1.2.3` 中，`configure` 执行后还会复核会话活跃、`view.parent == null` 且 View 未被同会话重复接管。挂载同步回调若关闭会话，本次挂载将被移除且不登记晚到节点。构造、配置或原生回调已经产生的业务副作用无法普遍回滚。

`ViewRef<V>` 从所属会话按身份和组件类型解析，释放后即失败。同一 key 更换组件类型须先显式 `release` 再重建，不提供隐式通用树 reconcile。外部仍持有原生 View 引用时仍可直接修改它，库不能撤销外部引用。

## 更新

`PropertySpec` 声明稳定属性 `id`、`effect`、所有权、`snapshot`、比较函数、`read`、`write` 和是否可合并。默认采用 `ALWAYS_WRITE`、`coalescible = false` 与保守 `effect`，避免误删事件和未知副作用。`EXCLUSIVE` 允许缓存确认值；`SHARED_READ` 每次比较当前 View getter；未知或外部多写场景保持 `ALWAYS_WRITE`。`ui-widgets` 内置 `Properties` 的 8 个工厂（`plainText`、`richText`、`textColor`、`visibility`、`checked` 及 `1.2.3` 新增且带 `@JvmStatic` 的 `alpha`、`enabled`、`contentDescription`）均返回缓存单例；`PropertyBinding.submit` 对 `coalescible = true` 属性走内部零闭包 `submitStateWithValue` 快路径。

可变输入必须经 `snapshot` 转为独立副本，或提供明确版本语义。`Properties.plainText()` 只适合无输入或过滤器副作用的不可变普通标签；`richText()` 保留每次 setter，span 对象的内部可变状态仍由调用方保证排队后不修改。输入编辑使用命令或业务控制器，不使用字符串去重代替 IME 协议。

主题或资源派生值需声明 `resourceSensitive = true`，提交时捕获资源和主题 token 并在实际写入前复核。`textColor()` 已启用该标记（且在 `textColors` 为有状态 `ColorStateList` 时跳过相等比较）；不依赖资源的模型值保持默认 `false`。原位换肤须由应用显式调用 `session.invalidateTheme()`（同时通知 `onResourcesChanged` 监听）或让上游外部资源源失效，不能仅比较 `Context` / `Theme` 对象地址。

状态按绑定与属性槽合并，命令按 FIFO 保留调用次数。有序 batch 在命令通道内保持相对顺序，但不是事务，也不隔离其他通道。失败报告包含阶段、项位置与此前应用数量；`effect` 仅作声明，不压制 Android 原生 `invalidate` / `requestLayout`。

对于可能拒绝或改写输入值的控件：`EXCLUSIVE` 下通过 getter 读回最终实际值并缓存；`SHARED_READ` 在写入前现场读取当前值用于相等比较；`ALWAYS_WRITE` 不读回也不比较。属性保留槽（`reserveProperties`）阻止 UI 与 Lumen、Drawable `UiSession.bindRecipeBackground` 等适配器同时声明同一属性。直接绕过协议的外部写入发生时，应用须选用实时读取、显式 `invalidate()` 或关闭比较。

## 生命周期

所有 View 与会话 API 均在主线程调用（后台可使用 `requestClose()` 或 `submit*Async`）。`detach` 推进 attach 代际、通知 `onDetach` 监听（`1.2.3` 新增）、在状态与代际未因重入改变时暂停调度器并清理待更新引用；`reattach` 恢复会话（`1.2.3` 在 `DETACHED` 下同时放行 `PAUSED` 与已显式 `recover()` 回到 `ACTIVE` 的调度器，并在恢复后复核调度器仍为 `ACTIVE`，拒绝未恢复的 `FAULTED` 及已 `requestClose()` 待决的会话），已授权的点击监听保持绑定寿命。`pauseForStop()` 与 `resumeFromStop()`（`1.2.3` 新增）提供轻暂停与恢复：不脱离、不清空队列且不推进 `attachDomain`，安全忽略已脱离、关闭或非活跃态（`openMeguvizUi()` 的 `UiScope` 在 Activity `ON_STOP`/`ON_START` 自动调用且不覆写宿主手工暂停）。`onReleaseHandle(ref, cleanup)`（`1.2.3` 新增）返回可取消的 `AutoCloseable` 节点释放句柄，手动关闭时即时从 `CleanupChain` 摘除。`invalidateResources()` 与 `invalidateTheme()` 均通知 `onResourcesChanged` 监听（`1.2.3` 新增）。`rebind` 先失效旧绑定，再经重入安全清理链释放其监听与属性槽（不抹除清理回调内重入绑定的新属性，合并清理与 `discardInvalid` 异常）。

`close` 先拒绝新提交、失效 token、关闭调度器，再经重入安全双向链表（`CleanupChain`）逆序释放节点监听、桥接注册与受管子树（并清空 `onDetach` / `onResourcesChanged` 监听表）。某一项释放失败时其余资源仍继续清理，全部异常合并报告（JVM `Error` 优先抛出）。`requestClose()` 区分后台受理与 owner 实际清理完成，不抢占已经进入的用户回调。代际计数溢出时替换域身份对象而非复用旧 token。theme、resource、attach、binding 分别独立管理代际；安装外部资源源（`ResourceAuthority`）时，失效必须交由上游控制，UI 不在同域重复计数。

## 恢复与扩展

`StateValue` 是封闭纯数据类型，其中 `StateValue.Decimal` 在 `1.2.3` 校验有限值并归一化 `-0.0` 为 `0.0`，`StateValue.Sequence` 与 `StateValue.Record` 实现基于内容的值深相等（`equals` / `hashCode`）；`StateCodec` 的 id/version 与组件 schema、SPI 各自独立变化。未知 codec 版本须在 `decode` 中明确拒绝或迁移。`StableIdStore` 保存映射并检查 id 冲突及类型/schema 变化，不依赖字符串 hash。

`ViewRestoration` 要求应用先恢复业务数据模型，再注册已建节点；仅保存焦点、选区和滚动，并在布局完成后带 token 恢复。`1.2.3` 中，`register` 与批量 `registerAll`（单次扫描已占用原生 ID 避免 O(N²) 遍历）在修改任何状态前校验会话/调度器活跃且失败完整回滚，`RestorationSnapshot.fromBundle` 新增 `@JvmStatic`；`restoreAfterLayout` 在调用前校验会话活跃、已保存快照为空时在取消待决监听后直接早退（跳过监听分配与 `requestLayout()`）、追踪附着前后的合并 `ViewTreeObserver` 并在完成后立刻清空单槽取消引用，且当布局完成前会话转为 `DETACHED` 时保留已保存的表现快照供 `reattach()` 后再次恢复。应用输入控制器在用户交互时调用 `userInteracted()` 撤销旧恢复。自定义控件的私有 hierarchy state 须自行提供纯数据 codec 或公开恢复适配。

`RegistrySnapshot.install`（`1.2.3` 新增 `@JvmStatic` 并改用显式迭代栈做依赖 DFS，避免深层依赖链递归栈溢出）安装时检查 SPI、能力集、依赖环、重复 id 与显式覆盖；一次 `resolve` 返回直接工厂 handle。稳态调用不再次遍历 provider，构造抛错也不切换其他 provider 重试。Registry 归会话所有，工厂闭包不得放入全局 `Context` 或 receiver 缓存。

## 兼容性基线与适用范围说明

- `1.2.0` 与当前 **`1.2.3`** 的公开 JVM 描述符均为 `1.0.0` 的严格超集（由 `build-logic/verification/legacy_abi.py check` 与 `verifyLegacyAbi` 在 `verifyHost` 中强制校验），范围覆盖公开 JVM 描述符（含 Kotlin 合成的默认参数入口）。
- Maven Central 已发布 `1.2.0`（Kotlin `2.4.21` / 元数据 `2.4.0`）保持不可变；当前仓库版本为 **`1.2.3`**（Kotlin `2.5.0` / 元数据 `2.5.0` / JDK `17`）。
- 公开 JVM 描述符兼容与主机单元测试通过不替代实际 Android/ART 设备、视觉渲染及性能测试；跨版本升级或涉及真实 View 行为的功能须经消费工程或设备测试复核。
