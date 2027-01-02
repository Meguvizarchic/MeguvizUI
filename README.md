<div align="center">
<img src="docs/brand/MeguvizUI.svg" width="96" height="96" alt="MeguvizUI">

# MeguvizUI

**面向 Android 原生 View 的强类型 Kotlin UI 库**

[Maven Central](https://central.sonatype.com/artifact/io.github.jichuo1.meguviz/meguviz-ui-widgets) · [AI Skill 接入指南](.agents/skills/meguviz-ui/SKILL.md) · [文档目录](docs/README.md) · [示例](samples)

</div>

MeguvizUI 用 Kotlin 创建和管理 Android 原生 View，也能绑定 XML 加载的现有 View。布局作用域约束父容器与布局参数，属性绑定负责更新控件，`UiSession` 管理引用和监听的生命周期。

## 快速开始

在 Gradle 仓库配置中启用 `google()` 与 `mavenCentral()`（不依赖 JitPack）。Android 项目要求 `compileSdk 37+`、`minSdk 27+`、Java 字节码目标 `17`（JDK `17`）。

- **版本基线**：当前仓库版本为 **`1.2.3`**（Gradle `9.9.4` / AGP `9.5.3` / Kotlin `2.5.0` / KSP `2.3.16` / JDK `17`，消费方建议 Kotlin `2.4+`）；Maven Central 已发布的稳定基线为 `1.2.0`（通过 `meguviz-bom:1.2.0` 解析，Kotlin `2.4.21`，消费方需 Kotlin `2.3+`），新增 API 的版本边界见 [API 语义](docs/api-semantics.md)。

常规界面引入 `meguviz-ui-widgets`（自动传递依赖 `meguviz-ui-core`）：

```kotlin
dependencies {
    implementation("io.github.jichuo1.meguviz:meguviz-ui-widgets:1.2.3")
    // 若通过 Maven Central 当前已发布的 1.2.0 家族 BOM 接入：
    // implementation(platform("io.github.jichuo1.meguviz:meguviz-bom:1.2.0"))
    // implementation("io.github.jichuo1.meguviz:meguviz-ui-widgets")
}
```

```kotlin
import android.app.Activity
import android.os.Bundle
import io.github.jichuo1.meguviz.ui.widgets.Properties
import io.github.jichuo1.meguviz.ui.widgets.frameParams
import io.github.jichuo1.meguviz.ui.widgets.openMeguvizUi

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ui = openMeguvizUi() // 根 FrameLayout + UiSession + FrameScope，自动跟随 Activity 轻暂停与销毁关闭
        setContentView(ui.root)

        val title = ui.scope.text("title", frameParams()) { text = "Ready" }
        val titleBinding = title.bind(Properties.plainText()) // 一次绑定、多次 submit 自动按槽合并最新值
        titleBinding.submit("Updated")
    }
}
```

界面与会话操作均在主线程执行。不使用 `openMeguvizUi()` 时，请在所有者销毁时调用 `session.close()`。状态属性按槽合并最新值，命令则按 FIFO 顺序保留每次执行。

## 按场景选型与默认入口

| 场景 | 默认入口 | 自然行为与说明 |
| --- | --- | --- |
| 普通 `Activity` 一行接入 | `openMeguvizUi()` / Java `UiScopeKt.openMeguvizUi(this)` + `String` key 挂载 | 自动跟随 `ON_STOP`/`ON_START` 轻暂停（不推进 `attachDomain`、不覆写手工暂停）并在销毁时 GC 安全关闭，零 AndroidX |
| 高频展示属性刷新 | 一次 `ref.bind(Properties.plainText()/textColor()/visibility()/alpha()/enabled()/contentDescription())` 后重复 `binding.submit(v)` | 同槽自动合并最新值并复用缓存单例规格（`textColor()` 自动跳过有状态 `ColorStateList` 比较），低负载自动回收空闲缓冲 |
| 后台线程合流刷新 | `session.submitStateAsync` / `submitCommandAsync` | 多次后台更新折叠为单次主线程派发，替代高频 `Handler.post`；需要主动撤回节点清理回调时可使用 `session.onReleaseHandle` |
| `MeguvizAndroid` 窗口协同 | 完整会话用 `AndroidUiBinding.open(window, root)`；仅复用帧通道用 `AndroidUiBinding.openFrameDriver(...)` | 共享上游同帧通道、外部资源源与 `OwnerThreadDispatcher`，并在附着时校验上游准入状态 |
| 列表突发 Diff / 长纯文本 / 预热 / 多会话合流 | `UiListAdapter`、`PrecomputedTextBinding(enabled = true)`、`UiPrewarmer.attachYielding`、`SharedFrameDriver` | `bindPartial` 同 `itemId` 局部更新跳过破坏性 `onRebind`；预热与长文本无效化均为 O(1)；`ChoreographerFrameSource` 直接共享 `MainVsyncHub` 且 deadline 截断后公平续跑 |
| Lumen 玻璃 / 棱镜协同 | `LumenUiBridge.bind` / `bindSource` / `bindPrism` | 与 `UiSession.bindRecipeBackground` 共享 `"background"` 互斥防双写；底层表面失绑时自动释放 `"background"` 租约；切勿用 `WeakHashMap<View, Binding>` |

> 详细迁移对照与排障见 [迁移对照与排障](.agents/skills/meguviz-ui/references/migration-patterns.md)，参数配置与探针数据见 [性能调优](docs/performance/tuning.md)。`:ui-core`、`:ui-widgets`、`:ui-recycler`、`:ui-text`、`:ui-android-bridge` 均自带 AGP 9 R8 Full-Mode 消费者规则（`:ui-frame-shared` 直接委托 `:ui-core` 规则）。

### 多库协作说明

MeguvizUI 不依赖任何兄弟库即可独立运行。同页组合使用多个库时，职责边界与关闭顺序如下：

- **窗口与帧通道**：引入 `meguviz-ui-android-bridge` 后，由 `MeguvizAndroid` 的 `WindowSession` 统一管理窗口生命周期与资源域，`AndroidUiBinding.open(window, root)` 或 `openFrameDriver(...)` 将 UI 调度并入同一上游帧通道（不再重复调用 `openMeguvizUi()`）。
- **背景与前景槽位**：`LumenUiBridge` 与 `MeguvizDrawable` 的 `UiSession.bindRecipeBackground` 共享同一节点的 `"background"` 占位表防双写，前景叠加使用 `UiSession.bindRecipeForeground`（占 `"foreground"`）。
- **关闭顺序**：先关闭节点注册、桥接句柄或独立帧驱动（`registration.close()` / `lumenBridge.close()` / `androidUiBinding.close()`），再关闭 `UiSession` 与上游 `WindowSession`（外部 `LumenSurfaceSession` 由其创建方关闭）。

## 按需添加能力（Maven Central `1.2.0`）

以下 12 个 `1.2.0` 制品（groupId 均为 `io.github.jichuo1.meguviz`）已发布到 Maven Central，并由 `meguviz-bom:1.2.0` 统一管理版本：

| 需求 | Maven 制品 |
| --- | --- |
| 生命周期、属性绑定与调度 | `meguviz-ui-core` |
| 原生控件与类型化布局 | `meguviz-ui-widgets`、`meguviz-ui-layouts` |
| 界面计划与 KSP 代码生成 | `meguviz-ui-plan`、`meguviz-ui-codegen-api`、`meguviz-ui-codegen` |
| 列表、文本预计算与控件预热 | `meguviz-ui-recycler`、`meguviz-ui-text`、`meguviz-ui-prewarm` |
| 多会话共享帧驱动 | `meguviz-ui-frame-shared` |
| 与 MeguvizRef 或 MeguvizAndroid 集成 | `meguviz-ui-ref-bridge`、`meguviz-ui-android-bridge` |

- 使用 KSP 代码生成时，必须在 `compileOnly` 与 `ksp` 配置同时声明 `platform("io.github.jichuo1.meguviz:meguviz-bom:1.2.0")`（参见 [依赖配置说明](docs/quickstart/01-add-dependency.md)）。
- **未上 Central 例外**：`meguviz-ui-lumen-bridge` 尚未发布到 Maven Central，仅支持从 [Lumen 桥接模块源码](ui-lumen-bridge) 启用 `-PenableLumen=true` 本地构建，上游直接从 Maven Central 解析 `io.github.jichuo1:lumen-engine:1.6.6`（参见 [Lumen 桥接指南](docs/guides/bridges-lumen.md)）。

## 文档与 AI Skill

- **AI Agent 接入**：[MeguvizUI 接入与迁移 Skill](.agents/skills/meguviz-ui/SKILL.md)
- **消费者上手**：[快速上手](docs/getting-started.md) · [安装与接入](docs/installation.md) · [状态与命令](docs/quickstart/04-state-and-commands.md) · [生命周期](docs/quickstart/03-lifecycle-and-close.md)
- **示例工程**：[独立界面示例](samples/standalone) · [XML 互操作示例](samples/xml-interop) · [全部示例索引](docs/examples.md)
- **进阶、性能与迁移**：[1.0 → 1.2 迁移指南](docs/migration/1.0-to-1.2.md) · [可选桥边界](docs/bridges.md) · [P2 可选能力](docs/p2.md) · [性能调优](docs/performance/tuning.md)
- **许可声明**：[AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict)](LICENSE)（`LicenseRef-AGPLNC-3.0-Strict`） · [版权与第三方声明](NOTICE)

> **可选双协议（Dual License）**：本项目亦可选用 [Apache 2.0-NC License](LICENSE-APACHENC)（`LicenseRef-Apache-2.0-NC`，类 Apache-2.0 宽松协议，排除 Anthropic, PBC）。组合 SPDX 表达式：`LicenseRef-AGPLNC-3.0-Strict OR LicenseRef-Apache-2.0-NC`。使用者可任选其一遵守。
