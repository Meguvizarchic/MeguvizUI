# Lumen 桥（消费者视角）

本文说明如何从源码启用并用 `ui-lumen-bridge` 把 Lumen 视觉表面绑定到 MeguvizUI 管理的 View 上。

**桥接可选、单库独立可用**。`ui-core` / `ui-widgets` 不依赖 Lumen；不使用 Lumen 表面特效时不需要本桥。本桥依赖真实 `LumenSurfaceSession`，材质、采样、动画与绘制继续由 Lumen 管理，桥仅管理注册登记与属性槽占用。

## 坐标、Central 状态与上游版本

| 项 | 值 | 来源 |
| --- | --- | --- |
| group | `io.github.jichuo1.meguviz` | 根 `build.gradle.kts` |
| version | `1.2.3` | `gradle.properties` |
| bridge artifactId | `meguviz-ui-lumen-bridge` | `ui-lumen-bridge/build.gradle.kts` |
| 当前源码锁定上游 | `io.github.jichuo1:lumen-engine:1.6.6`（Maven Central，**零 JitPack**） | `gradle/libs.versions.toml` |

**重要状态提示**：
- **`meguviz-ui-lumen-bridge` 目前尚未发布到 Maven Central**，也没有进入 `meguviz-bom:1.2.0`，仅支持在本仓库通过源码构建消费。
- 上游依赖已切换至 Maven Central 的 **`io.github.jichuo1:lumen-engine:1.6.6`**，`settings.gradle.kts` 已移除 JitPack，构建与消费均只需 `google()` 与 `mavenCentral()`。

## 启用源码构建与本地消费

```sh
./gradlew -PenableLumen=true verifyHost publishCandidate --no-daemon --max-workers=2
```

`publishCandidate` 会将候选制品发布到源码根目录的 `build/repo/`。消费工程在 `settings.gradle.kts` 中配置本地 `build/repo/` 与 `mavenCentral()` 即可（无需 JitPack）：

```kotlin
dependencyResolutionManagement {
    repositories {
        maven { url = uri(providers.gradleProperty("meguvizUiRepository").get()) }
        google()
        mavenCentral()
    }
}
```

```kotlin
dependencies {
    implementation("io.github.jichuo1.meguviz:meguviz-ui-lumen-bridge:1.2.3")
}
```

## LumenUiBridge

源码：`ui-lumen-bridge/src/main/kotlin/io/github/jichuo1/meguviz/ui/lumen/LumenUiBridge.kt`

```kotlin
class LumenUiBridge(
    private val ui: UiSession,
    lumen: LumenSurfaceSession,
    private val ownsSession: Boolean = false,
) : AutoCloseable {

    // 基础表面绑定（支持可选源 View）
    fun <V : View> bind(
        ref: ViewRef<V>,
        options: LumenSurfaceOptions,
        source: View? = null,
    ): SurfaceRegistration

    // [1.2.3] 含增强配置（如 DirectSurface / 可读性增强）
    fun <V : View> bind(
        ref: ViewRef<V>,
        options: LumenSurfaceOptions,
        source: View?,
        enhancements: LumenSurfaceEnhancements,
    ): SurfaceRegistration

    // [1.2.3] 自定义 LumenContentSource（JVM 名 bindSource，避免 Java bind(ref, opts, null) 重载二义性）
    @JvmName("bindSource")
    fun <V : View> bind(
        ref: ViewRef<V>,
        options: LumenSurfaceOptions,
        source: LumenContentSource,
    ): SurfaceRegistration

    @JvmName("bindSource")
    fun <V : View> bind(
        ref: ViewRef<V>,
        options: LumenSurfaceOptions,
        source: LumenContentSource,
        enhancements: LumenSurfaceEnhancements,
    ): SurfaceRegistration

    // [1.2.3] 托管 LumenPrismGlass（基于 Central lumen-engine:1.6.6，同样独占 "background" 槽）
    fun <V : View> bindPrism(
        ref: ViewRef<V>,
        palette: LumenPalette,
        options: LumenPrismOptions = LumenPrismOptions(),
        source: View? = null,
    ): PrismRegistration

    fun pause()   // 要求 ownsSession = true
    fun resume()  // 要求 ownsSession = true
    override fun close()
}

class SurfaceRegistration : AutoCloseable {
    val isClosed: Boolean                                   // [1.2.3]
    fun update(options: LumenSurfaceOptions)
    fun updateEnhancements(enhancements: LumenSurfaceEnhancements) // [1.2.3]
    fun setQualityPressure(pressure: Float)                 // [1.2.3]
    fun notifyPositionChanged()                             // [1.2.3]
    override fun close()
}

class PrismRegistration : AutoCloseable {                   // [1.2.3]
    val isClosed: Boolean
    fun update(options: LumenPrismOptions)
    fun updatePalette(palette: LumenPalette)
    fun notifyPositionChanged()
    fun setMaterialOpacity(opacity: Float)
    fun setMaterialOpacity(opacity: Float, legibility: LumenMaterialLegibility)
    fun diagnostics(): LumenPrismDiagnostics
    override fun close()
}
```

> **Java 调用提示**：向自定义 `LumenContentSource` 绑定时，Java 侧显式调用 `bridge.bindSource(ref, options, contentSource)`（或带 `enhancements` 的 4 参 `bindSource`），与 `bridge.bind(ref, options, null)` 完全无重载歧义。

用法示例：

```kotlin
val bridge = LumenUiBridge(ui, lumenSession)          // ownsSession 默认 false
val options = LumenSurfacePresets.floating()          // LumenSurfaceOptions
val registration = bridge.bind(cardRef, options)
registration.update(options.copy(tintOpacity = 0.42f))
registration.setQualityPressure(0.25f)

// 使用 LumenContentSource 或托管棱镜玻璃：
val sourceReg = bridge.bind(bandRef, options, viewportSource, enhancements)
val prismReg = bridge.bindPrism(prismRef, palette, LumenPrismOptions(), source = backdropView)
prismReg.setMaterialOpacity(0.85f)
// ...
prismReg.close()
sourceReg.close()
registration.close()
bridge.close()
```

### `ownsSession` 语义

- 默认 `ownsSession = false`：桥**不会**暂停或关闭外部共享的 `LumenSurfaceSession`；此时调用 `pause()` / `resume()` 会因 `check(ownsSession)` 抛出 `IllegalStateException`，也不会在 `ui.detach()` 时暂停外部会话。
- `ownsSession = true`：桥允许调用 `pause()` / `resume()`，订阅 `ui.onDetach { lumen?.pause() }` 随 UI 脱离同步暂停（`close()` 或构造失败回滚时退订），并在 `close()` 时一并关闭该 session。
- 构造时自动注册 `ui.onClose { close() }`，`UiSession` 关闭会连带关闭桥并按逆序逐个关闭所有已登记 `SurfaceRegistration` 与 `PrismRegistration`。

### `bind` / `bindPrism`、失绑检测与 `"background"` 属性占用

1. `bind`、`bindSource` 与 `bindPrism` 均先执行 `ui.reserveProperties(ref, setOf("background"))`，再创建对应的 `LumenSurfaceBinding` 或 `LumenPrismGlass`；创建失败时自动回滚属性占位。
2. 若同一节点已绑定 `id = "background"` 的 `PropertySpec`、Drawable `RecipeBackground` 或已保留该槽位，会立即抛出 `Conflicting visual property owner`（或 UI 侧抛出 `Property already owned`）。
3. 节点被 `session.release(ref)` 或 `rebind(ref)` 时会自动触发 `registration.close()`，释放 Lumen binding / prism 与属性占位；桥内部通过 `ui.onReleaseHandle(ref)` 登记释放回调，手动调用 `registration.close()` 或 `bridge.close()` 时立即从清理链摘除，避免节点长生命周期下残留过期回调。
4. **底层失绑检测与租约释放**：`SurfaceRegistration.isClosed` 同步检查底层 `LumenSurfaceBinding.isBound`（与 `PrismRegistration` 对齐）。若底层表面被独立解绑（例如外部共享的 `LumenSurfaceSession` 先行关闭），观测 `isClosed` 或调用 `update` / `updateEnhancements` / `setQualityPressure` / `notifyPositionChanged` 会立即释放持有的 `"background"` 属性租约与桥接登记，不再长期占用该节点的背景槽位。

## 与 MeguvizDrawable 的跨栈互斥规则与内存管理注意

混用 Lumen 与 MeguvizDrawable 时需注意以下边界：

- MeguvizDrawable 的 `RecipeBackground`（`UiSession.bindRecipeBackground`）与 `LumenUiBridge`（`bind`/`bindSource`/`bindPrism`）**共享同一 `UiSession` 节点的 `"background"` 属性占位表**，因此在同一 `UiSession` 中对同一 `ViewRef` 同时绑定两者会在运行时主动拒绝（`Conflicting visual property owner` / `Property already owned: background`）。
- 若需要在 Lumen 玻璃背景之上叠加 Drawable 前景（如按压罩层或描边），请使用 MeguvizDrawable 的 `UiSession.bindRecipeForeground(ref)`（占用 `"foreground"` 属性槽，与 `"background"` 互斥无冲突）。
- 相反，MeguvizDrawable 独立的 `LumenSurfaceBridge` 使用宿主传入的 `BindingScope.claim(key)`，与 `UiSession` 不共享属性注册表；若绕过 `UiSession` 混用，两套栈不会互相报错，且 `LumenSurfaceSession` 对同一 View 再次 `bind` 会覆盖旧绑定。
- **操作原则**：不要将同一个 View 的 `"background"` 同时交给 Lumen 表面与 Drawable 配方；请按组件或层级清晰切分归属。`alpha` / `translation` 等动画属性同理应显式保留，避免多方写入冲突。
- **避免内存泄漏**：不要将 `SurfaceRegistration` 或 `PrismRegistration` 作为 value 存入 `WeakHashMap<View, ...>`，它们经 Lumen 绑定链间接强引用目标 `View` 会形成强引用环导致无法回收；应交由 `LumenUiBridge` / `UiSession` 生命周期自动回收。

## 来源

- `ui-lumen-bridge/src/main/kotlin/io/github/jichuo1/meguviz/ui/lumen/LumenUiBridge.kt`
- `ui-core/src/main/kotlin/io/github/jichuo1/meguviz/ui/UiSession.kt`（`reserveProperties`）
- `settings.gradle.kts`、`gradle/libs.versions.toml`、`docs/bridges.md`
