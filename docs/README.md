# MeguvizUI 文档

本目录分为三类：**消费者文档**（将库接入应用）、**主题指南**（按专题深入）、**维护者文档**（构建、测量与校验本库）。桥接模块一律可选：单独使用 MeguvizUI 不需要任何桥接依赖，按需启用方式见[桥接说明](#桥接)。

## 消费者文档

| 文档 | 内容 |
| --- | --- |
| [AI Skill 接入与迁移](../.agents/skills/meguviz-ui/SKILL.md) | 四阶段接入与迁移工作流（含模块速查与排障参考） |
| [快速上手](getting-started.md) | 1 页速通：一行接入 `openMeguvizUi()`、场景选型与核心快路径 |
| [01 · 添加依赖](quickstart/01-add-dependency.md) | Maven Central `1.2.0`、`meguviz-bom`、双轨工具链与 KSP BOM 提醒 |
| [02 · 第一屏与挂载](quickstart/02-first-screen.md) | 最小 `Activity`、挂载 `TextView`、绑定属性 |
| [03 · 生命周期与关闭](quickstart/03-lifecycle-and-close.md) | 主线程约束、`close()`、`detach` / `reattach` 与防泄漏红线 |
| [04 · 状态与命令](quickstart/04-state-and-commands.md) | `PropertyBinding` 零闭包快路径、`UiScheduler`、批次操作 |
| [05 · 状态保存与恢复](quickstart/05-restoration.md) | `ViewRestoration` 与 `Bundle` |
| [示例索引](examples.md) | `samples/` 下各类样例的用途与构建入口 |

## 主题指南

| 文档 | 内容 |
| --- | --- |
| [DSL 与作用域](guides/dsl.md) | `ParentScope` / `FrameScope` / `LinearScope` / `nativeRow` 与布局参数 |
| [属性绑定](guides/properties.md) | `PropertySpec` 字段、`PropertyOwnership`、内置单例 `Properties` 与零闭包快路径 |
| [调度与背压](guides/scheduler.md) | 列式 `UiScheduler` / `UiFrameDriver` / `FrameBudget` / 跨线程异步提交 |
| [核心合同](contracts.md) | 类型、属性、更新、生命周期与恢复规范 |
| [安装与接入](installation.md) | 双轨工具链基线、Maven Central、BOM 与本地源码构建 |

### 桥接

桥接模块默认不参与源码构建，需显式 Gradle 开关启用；单独使用 core / widgets 时完全不需要引入桥。

| 文档 | 内容 |
| --- | --- |
| [可选桥边界](bridges.md) | 三座桥的接口边界、Central 上线现状与跨库协同规则 |
| [Android 桥](guides/bridges-android.md) | `meguviz-ui-android-bridge:1.2.0`、`AndroidUiBinding.open` 与 `openFrameDriver` |
| [Ref 桥](guides/bridges-ref.md) | `meguviz-ui-ref-bridge:1.2.0`、`RefBindingSession.attach` 与 `CodeScope` |
| [Lumen 桥](guides/bridges-lumen.md) | 仅源码构建的 `ui-lumen-bridge`（Central `lumen-engine:1.6.6`）、`bindSource`/`bindPrism` 与 `background` 互斥 |

### 性能

| 文档 | 内容 |
| --- | --- |
| [性能调优](performance/tuning.md) | P2 启用条件、容量与帧预算、快路径与反模式速查 |
| [测量方法](performance/measurement.md) | 复现 `SchedulerProbeV2` / `LatestWorkProbe` / 5 阶段 `JointPipelineProbe` 与设备 ABBA 基准 |
| [P2 可选能力](p2.md) | 各 P2 模块的验收基准数据、双端 0 分配与阈值说明 |

### 故障排查

| 文档 | 内容 |
| --- | --- |
| [常见问题 FAQ](troubleshooting/faq.md) | 主线程、key 冲突、属性冲突、`FAULTED`、恢复、防泄漏与窗口权限 |
| [异常消息目录](troubleshooting/error-catalog.md) | 源码逐字异常消息 → 触发条件 → 排查与解决 |

### 迁移

| 文档 | 内容 |
| --- | --- |
| [1.0 → 1.2 迁移指南](migration/1.0-to-1.2.md) | `1.0.0` → `1.2.0` 及当前 `main` 的 API 增量变化、行为调整与升级步骤 |

## 维护者文档

| 文档 | 内容 |
| --- | --- |
| [构建、验证与贡献](development.md) | 全桥与 P2 主机门禁、最新静默探针表、5 阶段联调探针与 ABI 规则 |
| [API 语义](api-semantics.md) | `1.2.0` / `main` API 语义细节与兼容性基线 |

## 版本与双轨 API 基线说明

- **Maven Central 已发布 `1.2.0`**：通过 `io.github.jichuo1.meguviz:meguviz-bom:1.2.0` 提供 12 个 MeguvizUI 制品（Kotlin `2.4.21` / `mv=2.4.0`，消费方 `2.3+`）。
- **当前 `main` 源码基线（下一发布版预备）**：Gradle `9.9.4` / AGP `9.5.3` / Kotlin `2.5.0`（`mv=2.5.0`，源码构建消费方 `2.4+`）/ KSP `2.3.16` / JDK `17`（零 JitPack，Lumen 桥锁定 Maven Central `io.github.jichuo1:lumen-engine:1.6.6`）。各文档均对 `main` 新增公开符号作显式标注。
- **未上 Central 例外**：`meguviz-ui-lumen-bridge` 仍仅支持源码构建。
- **API 与编译基线**：公开 JVM 描述符基线见 [api](../api)，可编译正负类型案例见 [compile-fixtures](../integration/compile-fixtures)。

[返回项目首页](../README.md)
