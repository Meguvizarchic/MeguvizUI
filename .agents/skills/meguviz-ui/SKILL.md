---
name: meguviz-ui
description: "为 Android 工程接入 MeguvizUI 1.2.3 / Central 1.2.0 或迁移存量原生 View 代码与 1.0.0 旧用法。用于新界面搭建强类型布局作用域、UiSession 生命周期托管、PropertyBinding 属性合并、UiScheduler 调度、ViewRestoration 表现恢复、RecyclerView/长文本预计算/预热/KSP 工厂扩展；以及存量命令式 findViewById + setter + Handler.post 刷 UI 迁移或 1.0.0 升级到 1.2.x。边界转交：窗口权限与独立窗口帧通道转交 MeguvizAndroid；动态代码域与反射调用规划转交 MeguvizRef；图片/Drawable 解码缓存与配方转交 MeguvizDrawable；模糊材质表面配置转交 LumenCoacervationEngine。"
---

# MeguvizUI 接入与迁移

MeguvizUI 是面向 Android 原生 `View` 的强类型 Kotlin UI 库，通过父布局作用域、属性绑定和主线程有界调度器管理界面生命周期；不依赖其他兄弟库即可独立运行。

## 第 1 阶段：盘点工程现状

修改任何代码前，先读取目标工程的构建脚本与现有界面入口，向用户输出简短评估后再动代码：

1. **工具链与版本说明**：检查 `build.gradle.kts`、`gradle/libs.versions.toml` 与 `gradle.properties`，确认 `compileSdk 37+`、`minSdk 27+`、JDK `17`（Java 字节码目标 `17`）：
   - **当前版本 `1.2.3`**：源码基线为 Gradle `9.9.4` / AGP `9.5.3` / Kotlin `2.5.0`（元数据 `2.5.0`，消费方需 Kotlin `2.4+`，推荐 `2.5.0`）/ KSP `2.3.16` / Central `io.github.jichuo1:lumen-engine:1.6.6`（零 JitPack），包含 `1.2.3` 新增 API（详见 [API 与模块速查](references/api-and-modules.md)）。
   - **历史 Maven Central 已发布 `1.2.0`**：制品以 Kotlin `2.4.21` 编译（元数据 `2.4.0`），消费方至少需 Kotlin `2.3+`；**不要在锁定 Central `1.2.0` 的工程中调用 `1.2.3` 新增符号**。
2. **存量界面与线程盘点**：梳理现有的 `findViewById`、手工 setter、后台线程 `Handler.post` 更新 UI、孤立 `ChoreographerFrameDriver`、XML `LayoutInflater`、`RecyclerView.Adapter` 与 `onSaveInstanceState` 逻辑。
3. **版本与桥接需求**：确认是否正在使用 `1.0.0` 旧接口（`session.bind`、`submitBatch(listOf(...))`），以及是否真实存在 `WindowSession`、`CodeScope` 或 `LumenSurfaceSession` 宿主。
4. **输出简短评估后动工**：在修改代码前先向用户列出：
   - 工程基线检查结果（`compileSdk`、`minSdk`、Kotlin、KSP 版本与目标依赖版本）；
   - 待迁移页面 / 控件适配范围（如命令式 `findViewById`、后台 `Handler.post`、XML 节点或 `1.0.0` 旧用法）；
   - 拟选模块与明确不引入的桥接清单，确认最小变更范围后再执行改造。

## 第 2 阶段：选择模块与接入依赖

`io.github.jichuo1.meguviz:meguviz-bom:1.2.0` 已发布到 Maven Central（零 JitPack），统一管理 MeguvizUI 的 12 个已发布 `1.2.0` 制品。**默认保持无桥独立接入，不要把未使用的可选桥接或 P2 模块写入依赖**。

| 使用场景 | 推荐模块坐标（`io.github.jichuo1.meguviz:*`） | 接入边界与说明 |
| --- | --- | --- |
| 常规原生界面与控件（必选） | `meguviz-ui-widgets` | 自动传递依赖 `meguviz-ui-core`；无桥独立可用；内置 `:ui-core`（含 `OneShotLegacy`）与 `:ui-widgets` R8 消费者规则 |
| 声明式数据计划 / 受限横向行 | `meguviz-ui-plan`、`meguviz-ui-layouts` | 动态计划拆分（显式迭代栈避免深层递归栈溢出）或受限横向行时按需添加 |
| 列表后台 Diff / 长文本 / 预热 | `meguviz-ui-recycler`、`meguviz-ui-text`、`meguviz-ui-prewarm` | 列表突发 Diff（`bindPartial` 同 `itemId` 跳过 `onRebind`，不支持拖拽同步原地 `notifyItemMoved`）、API 28+ 长纯文本（O(1) 失效与 `setText` `IAE` 回退）或分帧预热（O(1) 自愈与 `yielding`/`attachYielding`）；内置 `:ui-recycler`/`:ui-text` R8 消费者规则 |
| 多会话共享帧驱动 | `meguviz-ui-frame-shared` | 仅同线程多 `UiSession` 共存时选用；`ChoreographerFrameSource` 直接委托 `:ui-core` `ChoreographerFrameDriver` 共享 `MainVsyncHub`（复用 `:ui-core` R8 规则），deadline 截断后公平续跑；单会话无收益 |
| KSP 生成直接工厂 | `meguviz-ui-codegen-api` + `meguviz-ui-codegen` | 注解加 `compileOnly`，处理器加 `ksp` |
| 绑定 Ref 动态类 / Android 窗口 | `meguviz-ui-ref-bridge`、`meguviz-ui-android-bridge` | 仅当工程已有真实 `CodeScope` 或 `WindowSession`；`:ui-android-bridge` 内置 `-dontwarn android.app.MemoryBudgetManager*`；AGP 9 R8 Full-Mode 下用 Ref 桥动态构造自定义 View 时，宿主须保留目标 View 的 `<init>(Context)` |
| 绑定 Lumen 视觉表面 | `meguviz-ui-lumen-bridge`（**未上 Central**） | 仅可源码构建启用 `-PenableLumen=true`，上游直接解析 Maven Central `io.github.jichuo1:lumen-engine:1.6.6`（零 JitPack） |

**`meguviz-ui-codegen` 的 BOM 必填提醒**：Gradle 的 `ksp` 和 `compileOnly` 配置不会自动继承 `implementation(platform(...))`，使用 KSP 代码生成时必须在 `compileOnly` 与 `ksp` 同时显式声明 `platform("io.github.jichuo1.meguviz:meguviz-bom:1.2.0")`：

```kotlin
dependencies {
    val bom = platform("io.github.jichuo1.meguviz:meguviz-bom:1.2.0")
    implementation(bom)
    compileOnly(bom)
    ksp(bom)
    implementation("io.github.jichuo1.meguviz:meguviz-ui-widgets")
    compileOnly("io.github.jichuo1.meguviz:meguviz-ui-codegen-api")
    ksp("io.github.jichuo1.meguviz:meguviz-ui-codegen")
}
```

## 第 3 阶段：执行最小迁移与接入对齐

### 最小核心骨架（Kotlin）

```kotlin
class MainActivity : Activity() {
    private lateinit var ui: UiScope

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = openMeguvizUi() // 普通 Activity 自动托管 ON_STOP/ON_START 轻暂停与 GC 安全销毁；Java 用 UiScopeKt.openMeguvizUi(this)
        setContentView(ui.root)

        val title = ui.scope.text("title", frameParams()) { text = "Ready" }
        val titleBinding = title.bind(Properties.plainText())
        // 一次绑定、多次 submit 自动按槽合并最新值
        titleBinding.submit("Updated")

        // 后台线程切回主线程合并提交（多次后台更新只触发 1 次主线程派发）：
        val token = title.token()
        ui.session.submitStateAsync(slot = title, isValid = token::isCurrent) {
            title.get().text = "From background"
        }
    }
}
```

> 窗口与 Java 入口说明：
> - 若页面已有 `MeguvizAndroid` `WindowSession`：完整会话用 `AndroidUiBinding.open(windowSession, rootView)`（自动复用 `window.dispatcher()` 消除重复 `Handler`，附着时检查 `admissionClosed()`，且已注册进 `WindowSession` 生命周期，不要再额外 `openMeguvizUi()`）；仅需为独立 `UiScheduler` 复用窗口帧通道时用 `AndroidUiBinding.openFrameDriver(windowSession, rootView)`（内部通过 `FrameWorkReporter` 准确上报帧工作计数）；
> - 无 `Activity` 时直接构造 `UiSession(CreationEnvironment(themedContext))`（自定义派发器可用 3 参构造 `UiSession(env, driver, ownerDispatcher)`）搭配 `FrameScope(session, root)`；
> - Java 调用方通过 `ParentScope` 的 `String` key 重载（如 `ui.getScope().text("title", params)`）挂载控件；`Properties.{alpha, enabled, contentDescription}`、`AndroidUiBinding.{open, openFrameDriver}`、`RegistrySnapshot.install`、`RestorationSnapshot.fromBundle` 均带 `@JvmStatic`。

### 迁移、推荐用法与生命周期注意事项

1. **主线程、轻暂停与可取消清理**：`UiSession` 的创建、挂载、`PropertyBinding.submit`、释放与 `close()` 必须在主线程执行；手动创建的 `UiSession` 必须在宿主 `onDestroy()` 调用 `session.close()`，后台仅可调用 `session.requestClose()`。`UiSession` 提供 `onDetach(listener)`、`onResourcesChanged(listener)`（`invalidateTheme()` 与 `invalidateResources()` 均触发通知）、可取消节点释放句柄 `onReleaseHandle(ref, cleanup): AutoCloseable`（手动关闭时即时摘除），以及轻暂停入口 `pauseForStop()` / `resumeFromStop()`（不脱离、不清空队列、不推进 `attachDomain`；`openMeguvizUi()` 的 `UiScope` 在 `ON_STOP`/`ON_START` 自动调用且不覆写宿主手工暂停）。
2. **优先复用属性绑定而非手写闭包**：纯展示状态优先复用缓存单例 `Properties.plainText()`/`textColor()`/`visibility()`/`alpha()`/`enabled()`/`contentDescription()` 并通过 `PropertyBinding.submit(value)` 提交（`textColor()` 仅在 `textColors` 非空且非有状态 `ColorStateList` 时允许比较，避免漏写）；点击（`session.click`）、焦点、开关（`Properties.checked()`、`richText()`、`submitCommand`、`submitBatch`）走 FIFO 命令通道保留每次调用。
3. **属性所有权隔离与跨栈协同**：同一 `ViewRef` 上相同属性 `id` 只允许一个所有者；`LumenUiBridge`（`bind`/`bindSource`/`bindPrism`）与 `MeguvizDrawable` 的 `UiSession.bindRecipeBackground` **共享同一 `UiSession` `"background"` 占位表**（同节点混用会在运行时主动拒绝），前景叠加改用 Drawable 的 `UiSession.bindRecipeForeground`（占 `"foreground"`，可共存）；`PrecomputedTextBinding` 占 `"text"`。`LumenUiBridge` 的 `SurfaceRegistration.isClosed` 同步检测底层 `LumenSurfaceBinding` 失绑并即时释放 `"background"` 租约，且仅在 `ownsSession == true` 时订阅 `ui.onDetach { lumen?.pause() }`。
4. **避免 `WeakHashMap<View, Binding>` 内存泄漏**：`PropertyBinding`、`SurfaceRegistration`、`PrismRegistration`、`RefViewLease`、`Drawable` 等对象经会话/监听链间接强引用目标 `View`，将其作为 value 存入以 `View` 为 key 的 `WeakHashMap` 会形成强引用环无法 GC。应通过 `UiSession`、`session.onRelease(ref)` / `onReleaseHandle(ref)` 或显式字段 + `close()` 管理生命周期。
5. **消费返回结果、自适应调度与故障恢复**：检查 `SubmitResult`，处理 `Rejected`（`PAUSED` / `FAULTED` / `CLOSED` / `STATE_CAPACITY` / `COMMAND_CAPACITY` / `EMPTY_BATCH`）；进入 `FAULTED` 后须先同步真实 View 状态再调用 `scheduler.recover()`（`FAULTED → detach → recover → reattach` 已支持，`detach()` / `reattach()` 避免重入导致状态不一致）。调度器内置 `1 ms` 预留尾、连续 3 帧零剩余预算后的第 4 帧防饥饿放行 1 条、64 位饱和预算防溢出、系统时钟保守步长采样（覆盖全部帧路径，含 API < 33）、64 帧低载迟滞缩容与 `pause()` 空闲内存释放（含 `handoff*` 表缩容）；`ChoreographerFrameDriver` 仅为 `Looper.getMainLooper()` 保留双缓冲可复用 `MainVsyncHub` 槽位（非主 `Looper` 空闲仍移除以防泄漏）。
6. **预热、列表、长文本、合流驱动与 R8 边界**：`UiPrewarmer` 跳过已构建页面请使用 5 参 `PrewarmWork(isCurrent, isNeeded = { !built }, ...)`，冷启动超预算需继续推进时用 `UiPrewarmer.attachYielding(session)` / `yielding(...)`（自动联动 `onDetach`/`onResourcesChanged`/`onClose`，`checkScheduler()` 改用 O(1) 已清理操作数基线自愈，不再每帧全局扫描）；`UiListAdapter` 不可变模型选 4 参构造，同 `itemId` 且 `payloads` 非空时直接进 `bindPartial` 跳过破坏性 `onRebind(holder)`（未覆写默认回退推进代次并 `onRebind` + `bindFull`），拖拽同步原地 `notifyItemMoved` 列表不应硬套异步 Diff；`PrecomputedTextBinding` 改用 O(1) `invalidate()`/`close()`（去除全局 `discardInvalid()` 扫描并通过 `onReleaseHandle` 即时摘除），并在 `TextView.setText` 抛 `IllegalArgumentException` 时自动回退普通文本；`SharedFrameDriver` 在真实 deadline 截断后将延迟客户端放回队头并将 `rotationCursor` 复位为 `0`，`ChoreographerFrameSource` 直接委托 `ChoreographerFrameDriver` 共享 `MainVsyncHub`。AGP 9 R8 Full-Mode 下 `:ui-core`/`:ui-widgets`/`:ui-recycler`/`:ui-text`/`:ui-android-bridge` 已自带消费者规则（`:ui-frame-shared` 复用 `:ui-core` 规则）；仅使用 `ui-ref-bridge` 反射构造自定义 View 时，宿主须自行保留目标类的 `<init>(Context)`。
7. **状态恢复边界与 XML 渐进迁移**：`ViewRestoration` 仅保存恢复滚动、焦点与选区，**不恢复文本**，按 `恢复业务模型 -> register / registerAll -> restoreAfterLayout` 顺序执行（空快照在 `restoreAfterLayout` 早退跳过监听与 `requestLayout()`，布局完成前遇到 `DETACHED` 时保留已保存快照供重挂后恢复）；存量 XML 页面用 `session.inflate` 与 `session.borrow` 局部接管，按页面渐进替换。

> **按需深入阅读**：完整 12 个已发布制品坐标、`1.2.3` 与 Central `1.2.0` API 签名、Java 互操作与工具链基线见 [API 与模块速查](references/api-and-modules.md)；9 组常见误区与推荐写法对照、`1.0.0 -> 1.2.x` 升级表、关闭顺序与排障表见 [迁移对照与排障](references/migration-patterns.md)。

## 第 4 阶段：验证与交付清单

1. **消费方验证**：在接入工程执行编译、lint 与单元测试（例如 `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug`），确认无 KSP 生成缺失、API 版本差异冲突、主线程违例或属性槽重复。
2. **本库源码自检（与 `.github/workflows/verify.yml` 全量主机门禁一致）**：
   - 全桥 + 全量 P2：`./gradlew -PenableRef=true -PenableAndroid=true -PenableLumen=true -PenableP2=true verifyHost verifyP2 --no-daemon --max-workers=2`
   - 调度器与列表零分配探针：`./gradlew :ui-core:schedulerProbeV2 --no-daemon --no-configuration-cache` 与 `./gradlew -PenableRecycler=true :ui-recycler:latestWorkProbe --no-daemon --no-configuration-cache`
   - KSP 增量与负例校验：`python3 ui-codegen/verification/verify_codegen.py --workspace build/codegen-verify`
   - 仅核心最小构建：`./gradlew verifyHost --no-daemon --max-workers=2`
3. **回退与异常核对**：确认 `UiListAdapter` 在 `close()` 前已从 `RecyclerView` 解绑；确认未迁移页面的原 XML / View 入口仍可独立回退；确认所有 `onRelease` / `onClose` 清理闭包直接捕获原生 View 引用而非重新解析已释放 `ViewRef`。
4. **交付摘要**：简明汇报改动模块、新增依赖坐标、执行过的验证命令及实际结果，并标明仍需在真机测试的交互或性能项。
