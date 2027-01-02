# MeguvizUI 迁移对照与排障

本文档提供存量 Android 命令式代码迁移、MeguvizUI `1.0.0 -> 1.2.x` 升级、所有权与线程约束、高频排障以及安全回退方案。

## 1. 存量命令式代码迁移示例

### 1.1 `findViewById` + 手工 setter → `openMeguvizUi()` + `ViewRef.bind`

**迁移前（命令式裸写）**：

```kotlin
class OldActivity : Activity() {
    private lateinit var titleView: TextView
    private var clickListener: View.OnClickListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        titleView = findViewById(R.id.title)
        titleView.text = "Ready"
        val button = findViewById<Button>(R.id.action)
        button.setOnClickListener { titleView.text = "Clicked" }
    }
}
```

**迁移后（`1.2.0` 一行会话接入）**：

```kotlin
class NewActivity : Activity() {
    private lateinit var ui: UiScope

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = openMeguvizUi()
        setContentView(ui.root)

        lateinit var titleBinding: PropertyBinding<TextView, String>
        ui.scope.linear("container", frameParams()) {
            val title = text("title", linearParams()) { text = "Ready" }
            titleBinding = title.bind(Properties.plainText())
            val action = button("action", linearParams()) { text = "Go" }
            session.click(action) {
                titleBinding.submit("Clicked")
            }
        }
    }
}
```

- 普通 `Activity` 使用 `openMeguvizUi()` 即可自动跟随销毁关闭；非 `Activity` 场景（如 `Fragment` 视图或自定义容器）显式创建 `UiSession(CreationEnvironment(context))`，并在 `onDestroyView` / `onDestroy` 调用 `session.close()`。
- 不要在 `ParentScope` 上再包一层 `mountText` / `mountButton` 工具函数。

### 1.2 后台 `Handler.post` 频繁刷新 → `submitStateAsync` 帧内合流

**迁移前（每次后台结果都触发一次 `Handler.post` 派发）**：

```kotlin
executor.execute {
    repeat(100) { progress ->
        val text = "Progress: $progress%"
        mainHandler.post { progressView.text = text }
    }
}
```

**迁移后（有界 handoff + 单次主线程派发 + 帧内合并）**：

```kotlin
val progressRef = ui.scope.text("progress", linearParams()) { text = "0%" }
val token = progressRef.token()

executor.execute {
    repeat(100) { progress ->
        val latest = "Progress: $progress%"
        val result = ui.session.submitStateAsync(
            slot = progressRef,
            isValid = token::isCurrent,
        ) {
            progressRef.get().text = latest
        }
        if (result is SubmitResult.Rejected) {
            // 按 PAUSED / FAULTED / CLOSED / STATE_CAPACITY 处理背压，不静默吞掉
        }
    }
}
```

- **原因**：`PropertyBinding.submit()` 会校验主线程归属，不可在后台直接调用。`UiSession.submitStateAsync` / `submitCommandAsync` 在后台只写入有界 handoff；同一热槽的多次更新在合并前即已折叠，100 次后台更新只产生 1 次主线程派发。

### 1.3 存量 XML 渐进接管 → `session.inflate` + `session.borrow`

无法整屏重写为 Kotlin DSL 时，先保留原有 XML 和主题，用 `session.inflate` 与 `session.borrow` 接管动态更新节点（参考 `samples/xml-interop`）：

```kotlin
val themed = ContextThemeWrapper(this, R.style.PanelTheme)
val inflater = layoutInflater.cloneInContext(themed) // 保留 AppCompat Factory2
val panel = session.inflate(inflater, R.layout.native_panel, root, ViewKey("native-panel"))
val label = session.borrow(
    panel.get().findViewById<TextView>(R.id.xml_label),
    ViewKey("borrowed-label"),
    ComponentType("native.label", TextView::class.java),
)
val binding = label.bind(Properties.plainText())
```

- `borrow` 保留原生 View 树所有权；`session.release(label)` 或 `session.close()` 不会把借用的 View 从 XML 父容器移除。
- `inflate` 拒绝以 `<merge>` 作为根标签的布局文件。

### 1.4 列表后台 Diff → `UiListAdapter`

- **模型不可变（含 `val` 标识与 diff 字段）**：直接用 4 参构造器 `UiListAdapter(background, stableId, itemCallback, onDiffFailure)`，每次 `submitList` 在主线程只做一次数组拷贝。
- **模型包含可变字段**：使用 5 参构造器传入 `snapshotItem`，在主线程复制所有参与 ID 与 Diff 的字段。
- **异步绑定与局部刷新**：在 `bindFull` 中捕获 `val isCurrent = bindingToken(holder)`（按代次缓存），异步结果回到主线程先检查 `isCurrent()`；在 `onRebind(holder)` 释放该 holder 的旧会话绑定。同 `itemId` 且 `payloads` 非空的局部刷新会直接进入 `bindPartial` 并跳过破坏性 `onRebind(holder)`（未覆写默认推进代次并回退 `onRebind` + `bindFull`）。
- **关闭顺序**：`recyclerView.adapter = null` 先解绑，再调用 `adapter.close()`。

### 1.5 状态恢复边界 → 模型归业务，`ViewRestoration` 管表现

- `ViewRestoration` 只保存并恢复焦点、滚动位置和 `EditText` 选区，**不恢复文本**。
- `EditText` 设置 `isSaveEnabled = false`，由应用恢复业务草稿后，按 `register(path, ref, root)` -> `restoreAfterLayout(root)` 顺序调用（空快照自动早退，不挂监听也不触发 `requestLayout()`）；用户在恢复触发前输入时调用 `restoration.userInteracted()` 撤销过期恢复。

## 2. 常见误区与推荐写法对照

> 标注 `[1.2.3]` 的条目为当前仓库 `1.2.3` 新增 API，尚未包含在已发布的 Maven Central `1.2.0` 制品中。

| 场景 | 不推荐写法 | 推荐写法 | 说明 |
| --- | --- | --- | --- |
| 1. 高频展示属性刷新 | 每帧手写 `scheduler.submitState(slot) { view.text = v }`，或后台循环 `Handler.post` | 主线程一次绑定 `val b = ref.bind(Properties.plainText()/alpha()/enabled()/contentDescription())` 后反复 `b.submit(v)`；后台用 `session.submitStateAsync` | 同槽自动合并并复用缓存单例 `PropertySpec`（`textColor()` 仅在 `textColors` 非空且非有状态 `ColorStateList` 时允许比较），低载迟滞缩容 |
| 2. Activity 装配与销毁 | 手写 `FrameLayout` + `UiSession` + `FrameScope` + `onDestroy { session.close() }` | 普通 Activity 一行 `val ui = openMeguvizUi()`（Java: `UiScopeKt.openMeguvizUi(this)`） | 自动跟随 `ON_STOP`/`ON_START` 轻暂停（不推进 `attachDomain`、不覆写手工暂停），GC 安全销毁，零 AndroidX |
| 3. Java / 简洁挂载 key | Kotlin 满屏 `ViewKey("id")`；Java 无法拼写 value class 混淆名 `text-p42mYIk` | `ui.scope.text("id", frameParams())`（`@JvmOverloads` String key 重载） | 与 `ViewKey` 零额外分配等价；`Properties.{alpha,enabled,contentDescription}`、`AndroidUiBinding.{open,openFrameDriver}`、`RegistrySnapshot.install`、`RestorationSnapshot.fromBundle` 均带 `@JvmStatic` |
| 4. `WindowSession` 窗口协同 | 已有 `WindowSession` 却调 `openMeguvizUi()`、重复 `close()` 或另建孤立 `UiScheduler(ChoreographerFrameDriver())` | 完整会话用 `AndroidUiBinding.open(window, root)`（已挂入窗口生命周期并复用 `window.dispatcher()`）；仅复用帧通道用 `AndroidUiBinding.openFrameDriver(window, root)` `[1.2.3]` | 避免重复 `Handler` 与第二套帧循环；自定义宿主可用 3 参 `UiSession(env, driver, ownerDispatcher)` `[1.2.3]` |
| 5. 分帧预热与冷启动超预算 | 在 `PrewarmWork.isCurrent` 中判 `!built`（`step()` 建完后自判失效），或单步超 2 ms 被反复丢弃 | 5 参 `PrewarmWork(isCurrent, isNeeded = { !built }, ...)` + `UiPrewarmer.attachYielding(session)` `[1.2.3]` | `isNeeded` 跳过已建项不耗帧；`attachYielding` 自动联动 `onDetach`/`onResourcesChanged`/`onClose`，O(1) 状态自愈且超单步预算让步至下一帧 |
| 6. 列表突发更新与回收 | 不可变模型仍传逐项 `snapshotItem`；异步绑定不验 token；硬给拖拽同步 `notifyItemMoved` 列表套异步 Diff | 不可变模型用 4 参 `UiListAdapter` + `bindingToken(holder)` + `bindPartial` / `onRebind` 清理；先 `adapter = null` 再 `close()` | 双槽 `LatestWork` 双端 `0 B`；同 `itemId` 局部刷新直入 `bindPartial` 跳过 `onRebind`；含惰性 MainLooper、空表与头尾裁剪 Diff、`onFailedToRecycleView` 自动清理（拖拽同步重排列表保留原生 Adapter） |
| 7. 长纯文本标签 | 全量文本盲开 `PrecomputedTextBinding` 或拿 `plainText()` 绑 `EditText` | 默认关闭，仅对 API 28+ `>= 256` 字非编辑纯文本显式 `enabled = true` | 双槽 `LatestTextWork` 双端 `0 B`；O(1) `invalidate()`/`close()`（通过 `onReleaseHandle` 即时摘除）、惰性 MainLooper 与 `TextView.setText` 偶发 `IAE` 自动回退普通文本 |
| 8. Lumen 1.6.6 玻璃/棱镜 + Drawable 共存 | 裸调 `LumenSurfaceSession.bind` 与 UI/Drawable 互踩 `background`；Java 写 `bind(ref, opts, null)` 遇重载二义性 | `LumenUiBridge`: `bind(ref, opts, src, enh)` / `bindSource(ref, opts, contentSource[, enh])` / `bindPrism(...)` `[1.2.3]`；前景叠加用 Drawable `UiSession.bindRecipeForeground(ref)` | 与 `UiSession.bindRecipeBackground` 共享 `"background"` 互斥防双写；底层表面失绑时自动释放 `"background"` 租约；`"foreground"` 独立共存；Java `bindSource` 无重载歧义 |
| 9. 批量状态 / 恢复与因果命令 | 循环多次 `submitState` 或逐节点 `ViewRestoration.register` 遍历整树；把点击/焦点放入可合并状态通道 | 同语义状态用 `submitStates(List<StateUpdate>)`；批量恢复用 `ViewRestoration.registerAll(entries, root)` `[1.2.3]`；因果保次用 `submitBatch(op1, op2)` | 单次 owner 校验与树扫描；`CleanupChain` 重入安全 |

### 状态合并 vs 命令保次选型

| 更新特征 | 正确通道 | 推荐写法 | 误用后果 |
| --- | --- | --- | --- |
| 纯文本标签、颜色、可见性、透明度、可用态、无障碍描述 | 状态通道（`coalescible = true`） | `Properties.plainText()`、`textColor()`、`visibility()`、`alpha()`、`enabled()`、`contentDescription()`、`submitStates(...)` | — |
| 富文本 / `EditText` / 带 Filter 文本 | 命令通道（`coalescible = false`） | `Properties.richText()`、业务输入控制器 | 用 `plainText()` 会损坏 IME/span 状态 |
| 按钮点击、开关切换、焦点请求 | 命令通道（FIFO） | `session.click`、`Properties.checked()`、`submitCommand` | 状态合并会丢弃交互次数 |
| 多节点跨属性严格先后顺序 | 有序命令批次 | `session.scheduler.submitBatch(op1, op2)` | 仅用状态通道无跨槽严格次序 |

## 3. `1.0.0 -> 1.2.x` 升级对照

`1.2.0` 与 `1.2.3` 的公开 JVM 描述符均为 `1.0.0` 的严格超集（由 `verifyLegacyAbi` 锁定），保留了 7 参 `UiScheduler` 次级构造器，旧二进制可直接链接。

| 能力 | `1.0.0` 写法 | 推荐写法 | 起始版本与说明 |
| --- | --- | --- | --- |
| 依赖管理 | 逐个声明 `:1.0.0` | `platform("io.github.jichuo1.meguviz:meguviz-bom:1.2.0")` | **Central `1.2.0`**：12 个 UI 制品已全量发布 |
| Activity 入口 | 手工 `FrameLayout` + `UiSession` + `onDestroy` | `val ui = openMeguvizUi()` | **Central `1.2.0`**：托管销毁生命周期（`1.2.3` 增 `ON_STOP`/`ON_START` 轻暂停与 GC 安全修复） |
| Java/简洁挂载 key | `ViewKey("title")`（Java 无法调用） | `scope.text("title", params)` | **Central `1.2.0`**：`String` key `@JvmOverloads` 重载 |
| 属性绑定 | `session.bind(ref, spec)` | `ref.bind(spec)` + `Properties.{alpha,enabled,contentDescription}`（`1.2.3` `@JvmStatic`） | **Central `1.2.0` / `1.2.3`**：缓存单例 + 同槽零闭包合并 |
| 批量状态 / 命令 | 循环 `submitState` / `submitBatch(listOf(...))` | `submitStates(List<StateUpdate>)` / `submitBatch(op1, op2)` | **Central `1.2.0`**：单次 owner 校验与批内去重 |
| 跨线程提交 | 业务自行 `Handler.post` | `ui.session.submitStateAsync` / `submitCommandAsync` | **Central `1.2.0`**：有界 handoff + 一次主线程派发（`1.2.3` 含搭车补投与乱序回滚保护） |
| 会话事件、轻暂停与可取消清理 | 无 `onDetach`/`onResourcesChanged`/`onReleaseHandle`/`pauseForStop`，循环 `register` | `session.onDetach` / `onResourcesChanged` / `onReleaseHandle` / `pauseForStop` / `resumeFromStop`、`ViewRestoration.registerAll` | **`1.2.3`**：单次扫描防 O(N²)、空快照早退、`DETACHED` 保留已保存快照 |
| 多会话合流帧驱动 | 无此模块 | `meguviz-ui-frame-shared` (`SharedFrameDriver`) | **Central `1.2.0`**：同主线程多会话合流（`1.2.3` 直接共享 `MainVsyncHub` 且 deadline 截断后公平续跑） |
| Android 桥 / Ref 桥 | 1.0.0 无 Android 桥 | `meguviz-ui-android-bridge`、`meguviz-ui-ref-bridge` | **Central `1.2.0`**：均已随 BOM 发布 |
| 窗口帧驱动复用 / 派发器复用 | 孤立 `ChoreographerFrameDriver` / 重复 `Handler` | `@JvmStatic AndroidUiBinding.openFrameDriver(...)` / 3 参 `UiSession(..., ownerDispatcher)` | **`1.2.3`**：公开 `AndroidWindowFrameDriver` + `FrameWorkReporter` |
| 预热跳步 / 让步与列表优化 | `isCurrent` 手写 `var ran = false` 补丁 | 5 参 `PrewarmWork(..., isNeeded = ...)`、`UiPrewarmer.attachYielding`、`UiListAdapter` 空表/头尾裁剪 Diff 与 `bindPartial` | **`1.2.3`**：预热 O(1) 自愈、局部刷新跳过 `onRebind`、回收失败自动清理 |
| Lumen 1.6.6 源/增强/棱镜桥 | 仅 `bind(ref, opts, view)` | `bind(..., enh)`、`bindSource(...)`、`bindPrism(...)`、`SurfaceRegistration.isClosed` | **`1.2.3`（本地源码）**：基于 Central `lumen-engine:1.6.6`（失绑检测即时释放 `"background"` 租约） |

**行为差异提醒**：
- `ChoreographerFrameDriver` 在 API `33+` 改用 `postVsyncCallback` 获取真实帧 deadline（`estimated = false`），为 traversal/draw 预留 `1 ms` 尾部；`1.2.3` 仅为 `Looper.getMainLooper()` 保留双缓冲可复用的 `MainVsyncHub` 槽位（非主 `Looper` 空闲仍移除），`ChoreographerFrameSource` 直接委托该驱动共享同一 Hub。
- `UiScheduler` 在 `1.2.3` 增加 64 位饱和预算防溢出、连续 3 帧零剩余预算后第 4 帧放行 1 条防饥饿、默认 `System::nanoTime` 保守步长采样（覆盖全部帧路径，含 API < 33）、异步派发失败搭车补投、64 帧低载迟滞缩容与 `pause()` 空闲内存释放（含 `handoff*` 表缩容）；`UiPlan` 与 `RegistrySnapshot.install` 改用显式迭代栈避免深层递归栈溢出。
- `SHARED_READ` / `ALWAYS_WRITE` 不再执行不被读取的写后读回或额外快照；`Properties.textColor()` 仅在 `textColors` 非空且非有状态 `ColorStateList` 时允许比较；`PropertyBinding.submit`（`coalescible = true`）自动走列式状态表零闭包 `submitStateWithValue`。
- `Dp.pixels` / `Sp.pixels` 拒绝非有限值与非法密度；`Properties.visibility()` 校验 `VISIBLE`/`INVISIBLE`/`GONE`，`Properties.alpha()` 校验 `[0.0, 1.0]`，`StateValue.Decimal` 校验有限值；`UiSession.reattach()` 允许在 `DETACHED` 且已显式 `recover()` 为 `ACTIVE` 时恢复，并避免重入导致状态不一致；`invalidateTheme()` 同步通知 `onResourcesChanged` 监听。
- `:ui-core`/`:ui-widgets`/`:ui-recycler`/`:ui-text`/`:ui-android-bridge` 在 `1.2.3` 已自带 AGP 9 R8 Full-Mode 消费者规则（`:ui-frame-shared` 复用 `:ui-core` 规则）。

## 4. 生命周期、所有权与内存管理注意

1. **主线程独占**：除 `UiSession.requestClose()`、`submitStateAsync`、`submitCommandAsync` 外，所有会话、作用域、恢复与桥 API 只能在 Android 主线程调用。
2. **标准关闭顺序**（逆序释放，防止悬挂帧回调或上游已销毁）：
   - `RecyclerView`：`recyclerView.adapter = null` -> `adapter.close()`
   - `UiPlan`：`mountedPlan.close()` -> `session.close()`
   - 多会话共享驱动：`sessionA.close()` / `sessionB.close()` -> `sharedDriver.close()`
   - Android 桥：`androidUiBinding.close()` -> `windowSession.close()`（使用 `openFrameDriver` 时同样先 `driver.close()` 再 `windowSession.close()`）
   - Lumen 桥（默认 `ownsSession = false`）：`registration.close()` -> `lumenBridge.close()` -> `session.close()`（外部 `LumenSurfaceSession` 由其实际创建者关闭）
3. **跨栈 `background` 互斥与 `foreground` 共存**：`LumenUiBridge`（`bind`/`bindSource`/`bindPrism`）与 `MeguvizDrawable` 的 `UiSession.bindRecipeBackground` **共享同一 `UiSession` 节点的 `"background"` 属性占位表**，同节点混用会在运行时主动拒绝；前景叠加请使用 `UiSession.bindRecipeForeground`（占 `"foreground"` 槽）。仅当绕过 `UiSession` 混用独立 `BindingScope` 与裸 `LumenSurfaceSession.bind` 时才缺乏跨栈互斥检测。
4. **避免 `WeakHashMap<View, Binding>` 内存泄漏**：`PropertyBinding`、`SurfaceRegistration`、`PrismRegistration`、`RefViewLease`、`Drawable` 等对象通过内部会话或回调链间接强引用目标 `View`。若应用层用 `WeakHashMap<View, Binding>` 缓存这些句柄，value 强引用 key 会导致对象无法回收。应由 `UiSession` / `session.onRelease(ref)` / `onReleaseHandle(ref)` 或显式字段配对 `close()` 管理。

## 5. 高频报错排查表

| 报错关键词 | 常见原因 | 解决方案 |
| --- | --- | --- |
| `UI operation requires the main thread` | 在后台线程调用 `UiSession` / `PropertyBinding.submit` | 切回主线程或使用 `ui.session.submitStateAsync` / `submitCommandAsync` |
| `Session is not active` | 会话已 `close()`、处于 `DETACHED` 或调度器 `FAULTED` | 检查生命周期；detach 后 `reattach()`；FAULTED 先核对状态再 `recover()` |
| `Duplicate key in parent` | 同一父 `ViewGroup` 下挂载了重复 `ViewKey` | 换用唯一 key，或先 `session.release(oldRef)` 再重新挂载 |
| `Configure attached View to a parent before mount` | `mount` 的 `configure` 回调把未挂载的 View 提前加入父容器 | 保持 `configure` 仅配置属性，勿在回调内手动 `addView` |
| `Property already owned` | 同一节点重复绑定同 `id` 属性（如混用 `plainText` 与 `PrecomputedTextBinding`） | 每个属性 `id` 仅保留一个绑定，先 `close()` 旧绑定 |
| `Conflicting visual property owner` | 在已有属性后占用相同槽（如先绑 `"background"` 再绑 Lumen 或 Drawable 背景） | 明确单方归属；前景叠加改用 `bindRecipeForeground` |
| `Prism registration closed` / `Surface registration closed` | 棱镜或表面注册关闭后仍调 `update`/`setMaterialOpacity` 等 | 检查 `isClosed`，不要跨节点释放持有旧注册句柄 |
| `Dp value must be finite` / `Sp value must be finite` | 向 `Dp`/`Sp` 传入 `NaN` 或 `±Infinity` | 先用 `isFinite()` 校验输入尺寸 |
| `View alpha must be finite in [0.0, 1.0]` / `Invalid View visibility` | 向 `Properties.alpha()` / `visibility()` 传入越界值 | 分别传入 `[0.0, 1.0]` 有限值或 `VISIBLE`/`INVISIBLE`/`GONE` |
| `Explicit native ID ... must be managed by the caller's hierarchy restoration` | `View` 已手动设置 `id`，又交给 `ViewRestoration` 分配 | 移除手动 `view.id` 赋值，或完全由应用原生层级恢复管理该 id |
| `Detach the adapter from every RecyclerView before close` | 未先置空 `recyclerView.adapter` 即关闭 `UiListAdapter` | 先 `recyclerView.adapter = null`，再调 `adapter.close()` |
| Release R8 构建下 `RefBindingSession.viewFactory` 找不到 `<init>(Context)` | AGP 9 R8 Full-Mode 裁剪了仅反射构造的目标 View 构造器 | 在宿主 `proguard-rules.pro` 为目标 View 显式 `-keep class ... { public <init>(android.content.Context); }` |
| `Could not find ...:meguviz-ui-codegen:` | 在 `ksp(...)` 配置中遗漏 BOM 或版本 | 在 `ksp(platform(...))` 与 `compileOnly(platform(...))` 中同时引入 BOM |
| `Could not find ...:meguviz-ui-lumen-bridge` | 尝试从 Maven Central 拉取未发布的 Lumen 桥 | 改用本地源码构建 `-PenableLumen=true publishCandidate`（零 JitPack） |

## 6. 安全回退方案

- **页面级回退**：通过 `session.inflate` / `session.borrow` 接入的存量 XML 页面，只需移除 `UiSession` 装配并恢复原 `findViewById` 赋值即可直接退回原实现。
- **能力降级**：
  - `PrecomputedTextBinding` 出现设备字体/方向兼容疑虑时，将 `enabled = false` 即可立刻回退为普通 `TextView.setText`。
  - `SharedFrameDriver` 多会话合流不需要时，只需改回 `UiSession(CreationEnvironment(context))` 默认构造即可恢复每会话独立 `ChoreographerFrameDriver`。
  - `1.2.0` / `main` 升级遇到异常时，原有 `1.0.0` API（`session.bind`、`submitBatch(List)`、7 参 `UiScheduler`、4 参 `PrewarmWork`）全部保留，可局部回退到旧调用形式。
