# MeguvizUI API 与模块速查

本文档汇总 MeguvizUI 的全部制品坐标、工具链要求（已发布 Maven Central `1.2.0` 与当前仓库 `1.2.3`）、核心 API 签名及与家族其他库的边界。

## 1. 工具链与发布要求

来源：`gradle/libs.versions.toml`、`gradle/wrapper/gradle-wrapper.properties`、`gradle.properties` 及各模块 `build.gradle.kts`。

| 项目 | 要求 | 说明 |
| --- | --- | --- |
| `compileSdk` | `37` 或更新版本 | 库模块均在 `compileSdk = 37` 下编译与验证 |
| `minSdk` | `27` | 消费工程的 `minSdk` 不得低于 `27` |
| JDK / 字节码目标 | JDK `17`（`JVM_17`） | 全部 Android 与 JVM 模块固定 `JavaVersion.VERSION_17`（`major = 61`），未变更 |
| Kotlin 编译器 | Central `1.2.0` 需 `2.3+`；`1.2.3` 源码需 `2.4+` | 已发布 Central `1.2.0` 制品为 Kotlin `2.4.21`（元数据 `2.4.0`）；当前仓库（`1.2.3`）以 Kotlin `2.5.0` 编译（实测元数据 `2.5.0`，推荐 `2.5.0`） |
| KSP（仅 Codegen） | `2.3.16`（`1.2.3` 基线） | 仅使用 `meguviz-ui-codegen` 时需要启用 `com.google.devtools.ksp` 插件（已发布 `1.2.0` 为 `2.3.12`） |
| Gradle / AGP 基线 | Gradle `9.9.4` / AGP `9.5.3` | 当前仓库（`1.2.3`）源码构建锁定的版本基线（Android 模块使用 AGP 内置 Kotlin） |
| Maven 仓库 | `google()` 与 `mavenCentral()` | **零 JitPack**：`ui-lumen-bridge` 亦直接从 Maven Central 解析 `io.github.jichuo1:lumen-engine:1.6.6` |

> **发布边界提示**：当前仓库版本为 **`1.2.3`**；Maven Central 已发布的 `1.2.0` 制品遵循不可变原则。下文中标注 **`[1.2.3]`** 的新增公开符号尚未包含在已冻结的 Central `1.2.0` 制品中。

## 2. Maven 制品与版本说明（仓库 `1.2.3` / Central `1.2.0`）

统一 BOM（Central 已发布）：`io.github.jichuo1.meguviz:meguviz-bom:1.2.0`（统一管理家族 33 个 `1.2.0` 制品）。

### 2.1 已发布到 Maven Central 的 12 个制品（Central `1.2.0`，仓库 `1.2.3`）

groupId 均为 `io.github.jichuo1.meguviz`，当前仓库 `meguviz.version` 为 `1.2.3`（Central 已发布 `1.2.0`）。

| 源码模块 | artifactId | 核心职责与传递依赖 | 源码开关 |
| --- | --- | --- | --- |
| `:ui-core` | `meguviz-ui-core` | `UiSession`、`ViewRef`、`PropertySpec`、`UiScheduler`、`ViewRestoration`、`RegistrySnapshot` | 默认开启 |
| `:ui-widgets` | `meguviz-ui-widgets` | `openMeguvizUi()`、`ParentScope` / `FrameScope` / `LinearScope`、`Framework`、内置单例 `Properties`（`api` 传递 `ui-core`） | 默认开启 |
| `:ui-plan` | `meguviz-ui-plan` | `UiPlan`、`PlanNode`、`PlanComponent`、分阶段验证/解析/绑定/挂载（`api` 传递 `ui-core`） | `-PenablePlan=true` |
| `:ui-codegen-api` | `meguviz-ui-codegen-api` | `@GenerateUiFactory(id, schema)` 编译期源码注解 | `-PenableCodegen=true` |
| `:ui-codegen` | `meguviz-ui-codegen` | KSP 符号处理器 `UiFactoryProcessorProvider`（当前 `1.2.3` 依赖 `symbol-processing-api:2.3.16`） | `-PenableCodegen=true` |
| `:ui-recycler` | `meguviz-ui-recycler` | `UiListAdapter` 后台有界 Diff 列表适配（`api` 传递 `ui-core` 与 `recyclerview:1.4.0`） | `-PenableRecycler=true` |
| `:ui-text` | `meguviz-ui-text` | `PrecomputedTextBinding` 长纯文本异步预计算（`api` 传递 `ui-core`） | `-PenableText=true` |
| `:ui-layouts` | `meguviz-ui-layouts` | `nativeRow` 与 `NativeRowConstraints` 受限横向行（`api` 传递 `ui-widgets`） | `-PenableLayouts=true` |
| `:ui-prewarm` | `meguviz-ui-prewarm` | `UiPrewarmer` / `PrewarmWork` 分帧有界主线程预热（`api` 传递 `ui-core`） | `-PenablePrewarm=true` |
| `:ui-frame-shared` | `meguviz-ui-frame-shared` | `SharedFrameDriver` / `ChoreographerFrameSource` 多会话合流帧驱动（`api` 传递 `ui-core`） | `-PenableFrameShared=true` |
| `:ui-ref-bridge` | `meguviz-ui-ref-bridge` | `RefBindingSession`（`api` 传递 `ui-core` 与 `meguviz-ref-core:1.2.0`） | `-PenableRef=true` |
| `:ui-android-bridge` | `meguviz-ui-android-bridge` | `AndroidUiBinding` / `AndroidFrameDriver` / `AndroidWindowFrameDriver`（`api` 传递 `ui-core`、`meguviz-android-runtime:1.2.0`、`meguviz-android-window:1.2.0`） | `-PenableAndroid=true` |

> 内部辅助模块 `:ui-testkit`（提供 `VirtualFrameDriver`）不发布到 Maven Central，仅用于仓库内单元测试。启用全部 7 个 P2 能力时可用聚合开关 `-PenableP2=true`。

### 2.2 尚未发布到 Central 的例外模块

| 源码模块 | artifactId | 当前状态与使用方式 |
| --- | --- | --- |
| `:ui-lumen-bridge` | `meguviz-ui-lumen-bridge:1.2.3` | **尚未发布到 Maven Central**，仅可源码构建启用 `-PenableLumen=true` 并通过 `publishCandidate` 生成本地 Maven 仓库消费。源码 `gradle/libs.versions.toml` 锁定 **Maven Central `io.github.jichuo1:lumen-engine:1.6.6`**（零 JitPack，无需额外仓库配置）。 |

### 2.3 Gradle 依赖配置模板（含 BOM 与 KSP 提醒）

```kotlin
dependencies {
    val meguvizBom = platform("io.github.jichuo1.meguviz:meguviz-bom:1.2.0")
    implementation(meguvizBom)

    // 1. 常规界面（必需）
    implementation("io.github.jichuo1.meguviz:meguviz-ui-widgets")

    // 2. 可选 P2 扩展（按实际需要增删）
    // implementation("io.github.jichuo1.meguviz:meguviz-ui-recycler")
    // implementation("io.github.jichuo1.meguviz:meguviz-ui-text")
    // implementation("io.github.jichuo1.meguviz:meguviz-ui-layouts")
    // implementation("io.github.jichuo1.meguviz:meguviz-ui-prewarm")
    // implementation("io.github.jichuo1.meguviz:meguviz-ui-plan")
    // implementation("io.github.jichuo1.meguviz:meguviz-ui-frame-shared")

    // 3. 若启用 KSP 代码生成，compileOnly 与 ksp 必须各自显式引入 BOM（或手动指定 :1.2.0）
    // compileOnly(meguvizBom)
    // ksp(meguvizBom)
    // compileOnly("io.github.jichuo1.meguviz:meguviz-ui-codegen-api")
    // ksp("io.github.jichuo1.meguviz:meguviz-ui-codegen")

    // 4. 可选桥接（无对应兄弟宿主时勿添加）
    // implementation("io.github.jichuo1.meguviz:meguviz-ui-ref-bridge")
    // implementation("io.github.jichuo1.meguviz:meguviz-ui-android-bridge")
}
```

## 3. 核心 API 签名速查

### 3.1 一行入口与 Widgets 作用域（`io.github.jichuo1.meguviz.ui.widgets`）

```kotlin
fun Activity.openMeguvizUi(): UiScope // Java: UiScopeKt.openMeguvizUi(activity)

class UiScope(val session: UiSession, val root: FrameLayout) : AutoCloseable {
    val scope: FrameScope
    val isClosed: Boolean
    override fun close()
}

open class ParentScope<P : ViewGroup, LP : ViewGroup.LayoutParams>(
    val session: UiSession, val parent: P, val policy: ParentPolicy<P, LP>,
) {
    fun <V : View> view(key: ViewKey, type: ComponentType<V>, params: LP, factory: ViewFactory<V>, configure: V.() -> Unit = {}): ViewRef<V>
    fun text(key: ViewKey, params: LP, configure: TextView.() -> Unit = {}): ViewRef<TextView>
    fun edit(key: ViewKey, params: LP, configure: EditText.() -> Unit = {}): ViewRef<EditText>
    fun button(key: ViewKey, params: LP, configure: Button.() -> Unit = {}): ViewRef<Button>
    fun image(key: ViewKey, params: LP, configure: ImageView.() -> Unit = {}): ViewRef<ImageView>
    fun linear(key: ViewKey, params: LP, configure: LinearLayout.() -> Unit = {}, children: LinearScope.() -> Unit): ViewRef<LinearLayout>
    fun frame(key: ViewKey, params: LP, configure: FrameLayout.() -> Unit = {}, children: FrameScope.() -> Unit): ViewRef<FrameLayout>

    // String key 重载（带 @JvmOverloads，Java 与 Kotlin 均直接调用，与 ViewKey("...") 等价）
    @JvmOverloads fun <V : View> view(key: String, type: ComponentType<V>, params: LP, factory: ViewFactory<V>, configure: V.() -> Unit = {}): ViewRef<V>
    @JvmOverloads fun text(key: String, params: LP, configure: TextView.() -> Unit = {}): ViewRef<TextView>
    @JvmOverloads fun edit(key: String, params: LP, configure: EditText.() -> Unit = {}): ViewRef<EditText>
    @JvmOverloads fun button(key: String, params: LP, configure: Button.() -> Unit = {}): ViewRef<Button>
    @JvmOverloads fun image(key: String, params: LP, configure: ImageView.() -> Unit = {}): ViewRef<ImageView>
    @JvmOverloads fun linear(key: String, params: LP, configure: LinearLayout.() -> Unit = {}, children: LinearScope.() -> Unit): ViewRef<LinearLayout>
    @JvmOverloads fun frame(key: String, params: LP, configure: FrameLayout.() -> Unit = {}, children: FrameScope.() -> Unit): ViewRef<FrameLayout>
}

fun linearParams(width: Int = MatchParent, height: Int = WrapContent, configure: LinearLayout.LayoutParams.() -> Unit = {}): LinearLayout.LayoutParams
fun frameParams(width: Int = MatchParent, height: Int = WrapContent, configure: FrameLayout.LayoutParams.() -> Unit = {}): FrameLayout.LayoutParams
```

`Framework` 内置组件与工厂：`text`、`edit`、`button`、`image`、`linear`、`frame`、`scroll` 及对应 `*Factory`（`scroll` 需通过 `view(..., Framework.scroll, params, Framework.scrollFactory)` 挂载）。`Dp.pixels` / `Sp.pixels` 校验有限值、正密度与溢出并归一化 `-0.0f`；`openMeguvizUi()` 通过 `session.onClose` 保活 `UiScope` 并配合销毁钩子双弱引用实现 GC 安全销毁，同时在 Activity `ON_STOP`/`ON_START` 自动调用 `session.pauseForStop()`/`resumeFromStop()` 轻暂停（不推进 `attachDomain`、不覆写宿主手工暂停）。

### 3.2 会话、引用与属性（`io.github.jichuo1.meguviz.ui`）

```kotlin
class CreationEnvironment(
    val context: Context,
    val resourceOwner: String = "application",
    val resourceAuthority: ResourceAuthority? = null,
)

@JvmInline value class ViewKey(val value: String)

class ViewRef<V : View> internal constructor(...) {
    fun get(): V
    fun token(resources: Boolean = false): BindingToken
    fun <T> bind(property: PropertySpec<V, T>): PropertyBinding<V, T>
}

class UiSession : AutoCloseable {
    // 2 参构造（Central 1.2.0 已有；driver 默认 ChoreographerFrameDriver()）
    constructor(environment: CreationEnvironment, driver: UiFrameDriver = ChoreographerFrameDriver())
    // 3 参构造 [1.2.3]：复用宿主 OwnerThreadDispatcher（如 AndroidUiBinding），传 null 则共享主 Looper 派发器
    constructor(environment: CreationEnvironment, driver: UiFrameDriver, ownerDispatcher: OwnerThreadDispatcher?)

    val environment: CreationEnvironment
    val state: SessionState // ACTIVE, DETACHED, DISPOSED
    val scheduler: UiScheduler
    fun assertOwner()
    fun <P : ViewGroup, LP : ViewGroup.LayoutParams, V : View> mount(...): ViewRef<V>
    fun <V : View> borrow(view: V, key: ViewKey, component: ComponentType<V>): ViewRef<V>
    fun <P : ViewGroup, LP : ViewGroup.LayoutParams, V : View> transfer(view: V, parent: P, policy: ParentPolicy<P, LP>, params: LP, key: ViewKey, component: ComponentType<V>): ViewRef<V>
    fun inflate(inflater: LayoutInflater, resource: Int, parent: ViewGroup, key: ViewKey): ViewRef<View>
    fun <V : View> token(ref: ViewRef<V>, resources: Boolean = false): BindingToken
    fun <V : View, T> bind(ref: ViewRef<V>, property: PropertySpec<V, T>): PropertyBinding<V, T>
    fun <V : View> reserveProperties(ref: ViewRef<V>, ids: Set<String>): AutoCloseable
    fun <V : View> click(ref: ViewRef<V>, action: (V) -> Unit): AutoCloseable
    fun <V : View> onRelease(ref: ViewRef<V>, cleanup: () -> Unit)
    fun <V : View> onReleaseHandle(ref: ViewRef<V>, cleanup: () -> Unit): AutoCloseable // [1.2.3] 可取消的节点释放清理句柄
    fun onClose(cleanup: () -> Unit)
    fun onDetach(listener: () -> Unit): AutoCloseable             // [1.2.3] detach() 时通知，返回幂等反注册句柄
    fun onResourcesChanged(listener: () -> Unit): AutoCloseable   // [1.2.3] invalidateResources()/invalidateTheme() 时通知
    fun rebind(ref: ViewRef<*>)
    fun release(ref: ViewRef<*>)
    fun detach()
    fun pauseForStop(): Boolean                                   // [1.2.3] 轻暂停（不脱离、不清队列、不推进 attachDomain）
    fun resumeFromStop(): Boolean                                 // [1.2.3] 恢复由 pauseForStop() 暂停的调度器
    fun reattach() // [1.2.3] DETACHED 下放行 PAUSED 或已显式 recover() 为 ACTIVE 的调度器，拒绝 requestClose() 待决会话
    fun invalidateTheme()
    fun invalidateResources()
    fun requestClose(): CloseRequest
    fun submitStateAsync(slot: Any, isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult
    fun submitCommandAsync(isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult
    override fun close()
}
```

内置 `Properties`（`io.github.jichuo1.meguviz.ui.widgets.Properties`；8 个工厂均返回缓存单例，复用实例不重复构造；原有 5 项维持 `Properties.INSTANCE` 实例方法保 `1.0.0` 二进制兼容，后 3 项为 `1.2.3` 新增且带 `@JvmStatic`）：
- `plainText()`: `PropertySpec<TextView, String>`，`SHARED_READ`、`coalescible = true`（仅适合不可变普通标签，不适合 `EditText` 或带 filter 控件）。
- `richText()`: `PropertySpec<TextView, CharSequence>`，`ALWAYS_WRITE`、`coalescible = false`（`String`/`SpannedString` 透传，其余拷贝为 `SpannedString`）。
- `textColor()`: `PropertySpec<TextView, Int>`，`SHARED_READ`、`coalescible = true`、`resourceSensitive = true`（`comparisonAllowed` 仅在 `textColors` 非空且非有状态 `ColorStateList` 时允许比较，避免覆盖状态色表时误跳过）。
- `visibility()`: `PropertySpec<View, Int>`，`SHARED_READ`、`coalescible = true`（`1.2.3` 校验 `VISIBLE`/`INVISIBLE`/`GONE`）。
- `checked()`: `PropertySpec<CompoundButton, Boolean>`，`ALWAYS_WRITE`、`coalescible = false`（保留重复切换）。
- `alpha()`（`1.2.3`，`@JvmStatic`）: `PropertySpec<View, Float>`，`EffectMask.PAINT`、`SHARED_READ`、`coalescible = true`（校验有限值 `[0.0, 1.0]` 并归一化 `-0.0f`）。
- `enabled()`（`1.2.3`，`@JvmStatic`）: `PropertySpec<View, Boolean>`，`EffectMask.PAINT or SEMANTICS`、`SHARED_READ`、`coalescible = true`。
- `contentDescription()`（`1.2.3`，`@JvmStatic`）: `PropertySpec<View, CharSequence?>`，`EffectMask.SEMANTICS`、`SHARED_READ`、`coalescible = true`（快照可变文本）。

> **零闭包提交**：当 `PropertySpec.coalescible = true` 时，`PropertyBinding.submit(value)` 会复用缓存的校验与写入闭包，直接走内部 `UiScheduler.submitStateWithValue` 将快照值写入列式状态表 `payloads`，避免每次提交分配捕获闭包。

### 3.3 调度器与异步提交通道（`io.github.jichuo1.meguviz.ui.scheduler`）

```kotlin
fun interface OwnerThreadDispatcher {
    fun post(callback: Runnable): Boolean
}

interface FrameWorkReporter { // [1.2.3] 零分配上报当帧处理操作数，供桥接层驱动读取
    fun lastFrameWorkCount(): Int
}

class UiScheduler(
    driver: UiFrameDriver,
    assertOwner: () -> Unit,
    val stateCapacity: Int = 256,
    val commandCapacity: Int = 256,
    val maxOperationsPerFrame: Int = 64,
    val maxFrameWorkNanos: Long = 2_000_000,
    nanoTime: () -> Long = System::nanoTime,
    dispatcher: OwnerThreadDispatcher? = null, // 另有 7 参次级构造器，dispatcher 默认为 null
) : AutoCloseable {
    fun submitState(slot: Any, isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult
    fun submitStates(updates: List<StateUpdate>): SubmitResult
    fun submitCommand(isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult
    fun submitBatch(operations: List<ScheduledOperation>): SubmitResult
    fun submitBatch(vararg operations: ScheduledOperation): SubmitResult
    fun submitStateAsync(slot: Any, isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult
    fun submitCommandAsync(isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult
    fun pause(clearPending: Boolean = true)
    fun resume()
    fun recover()
    fun discardInvalid()
}
```

`SubmitResult` 取值：`Accepted`、`Coalesced`、`Rejected(reason: RejectionReason)`；`RejectionReason` 取值：`PAUSED`、`FAULTED`、`CLOSED`、`STATE_CAPACITY`、`COMMAND_CAPACITY`、`EMPTY_BATCH`。`1.2.3` 自适应特性：`ChoreographerFrameDriver` 仅为 `Looper.getMainLooper()` 保留双缓冲可复用的 `MainVsyncHub` 槽位（非主 `Looper` 空闲仍移除以防泄漏）；`UiScheduler` 支持异步派发失败搭车补投与多线程乱序回滚保护、64 位饱和帧预算防溢出、连续 3 帧零剩余预算后第 4 帧放行 1 条防饥饿、默认 `System::nanoTime` 下保守步长时钟采样（覆盖全部帧路径，含 API < 33）、连续 64 帧低载迟滞缩容及 `pause()` / `close()` 空闲内存释放（含 `handoff*` 表缩容）。

### 3.4 状态恢复、P2 模块与可选桥入口

| 类 / 方法 | 包名 | 关键用途（含 `[1.2.3]` 增量标注） |
| --- | --- | --- |
| `ViewRestoration` / `RestorationSnapshot` | `io.github.jichuo1.meguviz.ui.state` | 登记稳定 path 与 id，布局后恢复焦点、选区与滚动；不恢复文本（`1.2.3` 新增单次扫描批量 `registerAll`、空快照 `restoreAfterLayout` 早退、`DETACHED` 保留已保存快照与 `@JvmStatic RestorationSnapshot.fromBundle`） |
| `RegistrySnapshot` | `io.github.jichuo1.meguviz.ui.extensions` | 静态扩展解析快照（`1.2.3` 为 `install` 新增 `@JvmStatic` 并改用显式迭代栈避免深层依赖链栈溢出） |
| `UiPlan` / `PlanNode` / `PlanComponent` / `MountedUiPlan` | `io.github.jichuo1.meguviz.ui.plan` | `validate() -> resolve() -> bind() -> mount()` 分阶段纯数据挂载（`1.2.3` 全流程改用显式迭代栈避免栈溢出，并主动感知直接关闭的 `UiSession`） |
| `@GenerateUiFactory(id, schema = 1)` | `io.github.jichuo1.meguviz.ui.codegen` | 为 public 顶层非泛型单一非空 `Context` 构造 View 生成 `*UiGenerated` 与 `*ViewRef` |
| `UiListAdapter` | `io.github.jichuo1.meguviz.ui.recycler` | 后台有界 Diff 列表适配（4 参不可变路径 / 5 参 `snapshotItem`）；双槽 `LatestWork` 双端 `0 B`；`1.2.3` 含惰性 MainLooper、后台空表与头尾裁剪 Diff、同 `itemId` 局部刷新直入 `bindPartial` 跳过 `onRebind`、按代次缓存 `bindingToken(holder)`、`onFailedToRecycleView` 与 R8 消费者规则 |
| `PrecomputedTextBinding` | `io.github.jichuo1.meguviz.ui.text` | 默认关闭（`enabled = false`），API 28+ 长纯文本异步预计算，占用 `"text"`；双槽 `LatestTextWork` 双端 `0 B`；`1.2.3` 含 O(1) `invalidate()`/`close()`（去全局 `discardInvalid()` 扫描并通过 `onReleaseHandle` 即时摘除）、复用状态闭包、减少 `Params` 克隆、惰性 MainLooper、`setText` `IAE` 回退、API 33 隔离与 R8 消费者规则 |
| `ParentScope.nativeRow` / `NativeRowConstraints` | `io.github.jichuo1.meguviz.ui.layouts` | 受限横向 `LinearLayout`，限制初始子控件数 `1..32`（默认 `8`） |
| `UiPrewarmer` / `PrewarmWork` | `io.github.jichuo1.meguviz.ui.prewarm` | 复用调度器每帧至多 1 个预热单元；`1.2.3` 含 5 参 `PrewarmWork.isNeeded`、O(1) 已清理操作数自愈（去每帧全局 `discardInvalid()` 扫描）、`attach`/`attachYielding` 自动联动 `onDetach`/`onResourcesChanged`/`onClose` 及 `yielding`/`attachYielding` 模式 |
| `SharedFrameDriver` / `ChoreographerFrameSource` | `io.github.jichuo1.meguviz.ui.frames` | 同主线程多 `UiSession` 合流到单次平台帧回调；上限 256 个待处理请求；`1.2.3` 中 `ChoreographerFrameSource` 直接委托 `:ui-core` `ChoreographerFrameDriver` 共享 `MainVsyncHub`，deadline 截断后延后客户端放回队头并将 `rotationCursor` 复位为 `0`，支持空闲缓冲迟滞缩容 |
| `AndroidUiBinding` / `AndroidWindowFrameDriver` / `AndroidFrameDriver` | `io.github.jichuo1.meguviz.ui.android` | `open(window, root)` 接入 `WindowSession` 帧通道、外部资源源、复用 `window.dispatcher()` 并在附着时检查 `admissionClosed()`；`1.2.3` 新增公开 `AndroidWindowFrameDriver`（含 `isClosed`，经 `FrameWorkReporter` 准确上报帧工作数）并为 `AndroidUiBinding.open` 与两项 `openFrameDriver` 补齐 `@JvmStatic` |
| `RefBindingSession.attach(ui, code)` | `io.github.jichuo1.meguviz.ui.ref` | 借用 `CodeScope` 创建 `RefViewFactory` 与 `RefViewLease`；AGP 9 R8 Full-Mode 下宿主须为反射构造的目标 View 保留 `<init>(Context)`（及反射查询的方法） |
| `LumenUiBridge` / `SurfaceRegistration` / `PrismRegistration` | `io.github.jichuo1.meguviz.ui.lumen` | 占用 `"background"` 槽，基于 Central `lumen-engine:1.6.6`；`1.2.3` 新增 `bind(..., enhancements)`、`@JvmName("bindSource") bind(..., LumenContentSource[, enhancements])`、`bindPrism(ref, palette, options, source: View?) -> PrismRegistration` 与 `SurfaceRegistration.{isClosed, updateEnhancements, setQualityPressure, notifyPositionChanged}`；`SurfaceRegistration` 自动检测底层失绑并即时释放 `"background"` 租约，托管模式（`ownsSession = true`）随 `ui.onDetach` 暂停，并通过 `onReleaseHandle` 即时摘除 |

### 3.5 R8 Full-Mode 消费者规则（`1.2.3`）

- `:ui-core`/`:ui-widgets`/`:ui-recycler`/`:ui-text`/`:ui-android-bridge` 均自带 `consumer-rules.pro` 随 AAR 自动合并：隔离 `ChoreographerFrameDriver`（`LegacySlot`/`OneShotLegacy`/`VsyncDriver`/`VsyncDelivery`）、`ActivityCallbacksApi29` 与 `PrecomputedTextBinding`（`Platform28`/`Platform31`/`Platform33`），按原名保留 `ExecutionSlot.flags` 与 `TextExecutionSlot.flags` 供 `AtomicIntegerFieldUpdater` 解析，并在 `:ui-android-bridge` 附带 `-dontwarn android.app.MemoryBudgetManager*`；`:ui-frame-shared` 因直接委托 `ChoreographerFrameDriver` 而复用 `:ui-core` 既有规则。
- 使用 `meguviz-ui-ref-bridge` 反射构造自定义 View 时，宿主须在自己的 `proguard-rules.pro` 为反射目标类保留 `<init>(Context)`（或自定义 `parameterTypes` 对应构造器）及反射调用的方法。

## 4. 家族跨库协同边界

- **单独使用 MeguvizUI**：标准 Android `Activity` / `Fragment` 直接用 `openMeguvizUi()` 或 `UiSession(CreationEnvironment(context))`，不引入任何桥模块。
- **与 `MeguvizAndroid` 配合**：存在 `WindowSession` 时才引入 `meguviz-ui-android-bridge`。需要完整会话用 `AndroidUiBinding.open(window, root)`；仅需独立 `UiScheduler` 共享窗口帧通道时用 `AndroidUiBinding.openFrameDriver(window, root)`（`1.2.3` `@JvmStatic`），不要另建孤立的 `ChoreographerFrameDriver` 或第二套 `Handler`。
- **与 `MeguvizRef` 配合**：仅动态加载未知 `View` 类或延迟方法调用时引入 `meguviz-ui-ref-bridge`（AGP 9 R8 Full-Mode 下由宿主为动态目标 View 保留 `<init>(Context)`）；静态已知类型直接写 Kotlin 工厂或 `@GenerateUiFactory`。
- **与 `MeguvizDrawable` / `Lumen` 的冲突避让与前景共存**：
  - `LumenUiBridge`（`bind`/`bindSource`/`bindPrism`）与 `MeguvizDrawable` 的 `UiSession.bindRecipeBackground(ref)` **共享同一 `UiSession` 节点的 `"background"` 属性占位表**，同节点混用会在运行时主动抛出 `Conflicting visual property owner` / `Property already owned: background`；
  - 若需在 Lumen 玻璃背景上叠加 Drawable 前景（如按压态/边框），可使用 `MeguvizDrawable` 的 `UiSession.bindRecipeForeground(ref)`（占用 `"foreground"` 槽，与 `"background"` 互斥无冲突）；
  - 仅当绕过 `UiSession` 直接混用 `MeguvizDrawable` 独立的 `LumenSurfaceBridge`（走 `BindingScope.claim`）与外部 `LumenSurfaceSession.bind` 时，两套注册表互不可见且后绑会覆盖前绑。
- **避免内存泄漏**：请勿将 `PropertyBinding`、`SurfaceRegistration`、`PrismRegistration`、`RefViewLease`、`Drawable` 等对象作为 value 存入 `WeakHashMap<View, ...>`，它们间接强引用目标 `View` 会形成强引用环导致无法回收。
