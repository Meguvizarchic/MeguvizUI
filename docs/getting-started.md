# 消费者快速上手

本页为 1 页速通指南，目标是在约 5 分钟内跑通第一个界面并掌握核心快路径；分步详解见 [五步跑通](#五步跑通)，源码构建与维护请查看 [安装与接入](installation.md) 与 [构建、验证与贡献](development.md)。

## 先决条件

- **Android 与 JDK**：`compileSdk 37+`、`minSdk 27+`、JDK `17`（Java 字节码目标 `17`）；仓库启用 `google()` 与 `mavenCentral()`（**零 JitPack**）。
- **Kotlin 版本**：
  - 消费 **Maven Central `1.2.0`**：至少需 **Kotlin `2.3+`**（制品以 `2.4.21` 编译，元数据 `2.4.0`）。
  - 消费 **当前 `main` 本地源码构建（`1.2.3`）**：需 **Kotlin `2.4+`**（推荐 `2.5.0`，源码基线为 Kotlin `2.5.0` / 元数据 `2.5.0` / KSP `2.3.16`）。
- 常规应用接入 `meguviz-ui-widgets` 即可，它会自动传递依赖 `meguviz-ui-core`（参见 [01 · 添加依赖](quickstart/01-add-dependency.md)）。

## 一行接入（普通 `Activity` 推荐）

`Activity.openMeguvizUi()` 一步创建根 `FrameLayout`、`UiSession` 与 `FrameScope`，并随 Activity 销毁自动关闭（源码：`ui-widgets/.../UiScope.kt`）：

```kotlin
package com.example.demo

import android.app.Activity
import android.os.Bundle
import io.github.jichuo1.meguviz.ui.widgets.Properties
import io.github.jichuo1.meguviz.ui.widgets.frameParams
import io.github.jichuo1.meguviz.ui.widgets.openMeguvizUi

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ui = openMeguvizUi()      // 根 FrameLayout + UiSession + FrameScope
        setContentView(ui.root)

        val title = ui.scope.text("title", frameParams()) { text = "Hello, MeguvizUI" }
        // 快路径：一次绑定、多次 submit，自动走内部零闭包 submitStateWithValue 与列式状态表
        val titleBinding = title.bind(Properties.plainText())
        titleBinding.submit("Updated")
    }
    // 无需手写 onDestroy：Activity 销毁时弱引用销毁钩子自动反注册并关闭会话。
}
```

- **幂等与 GC 安全销毁**：同一 `Activity` 再次调用返回同一个未关闭实例；`1.2.3` 由 `session.onClose` 持有 `UiScope` 并在关闭时立刻清空（不形成 `Activity -> Hook -> UiScope` 强引用环），同时销毁钩子双弱引用 `UiScope` 与 `UiSession`，即使未显式保存 `UiScope` 变量也会在 `Activity` 销毁时可靠关闭会话；主动 `ui.close()` 后再次调用会建立新会话。
- **无 AndroidX 依赖**：裸 `android.app.Activity` 即可使用；非主线程或已销毁的 `Activity` 直接抛异常。
- **非 `Activity` / `Fragment` 宿主**：显式创建 `UiSession(CreationEnvironment(themedContext))` 并在宿主销毁处调用 `session.close()`（完整示例见 [02 · 显示第一屏](quickstart/02-first-screen.md)）。
- **已有 `WindowSession` 窗口**：不调用 `openMeguvizUi()`，改用 Android 桥的 `AndroidUiBinding.open(window, root)`；仅复用帧通道给独立 `UiScheduler` 时用 `AndroidUiBinding.openFrameDriver(window, root)`（`1.2.3`，见 [Android 桥](guides/bridges-android.md)）。

> 若工程尚未从 `1.0.0` 升级到 `1.2.0`，旧版没有 `openMeguvizUi()`、`ViewRef.bind(...)` 与 `String` key 重载，需沿用 `session.bind(view, Properties.plainText())` 与 `ViewKey("title")`。升级对照见 [1.0 → 1.2 迁移指南](migration/1.0-to-1.2.md)。

### Java 一行接入

Java 调用方使用静态入口 `UiScopeKt.openMeguvizUi(this)` 并通过 `ParentScope` 的 `String` key 重载挂载控件：

```java
import android.app.Activity;
import android.os.Bundle;
import android.widget.FrameLayout;
import android.widget.TextView;
import io.github.jichuo1.meguviz.ui.ViewRef;
import io.github.jichuo1.meguviz.ui.widgets.Properties;
import io.github.jichuo1.meguviz.ui.widgets.UiScope;
import io.github.jichuo1.meguviz.ui.widgets.UiScopeKt;

public final class MainActivity extends Activity {
    private UiScope ui;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ui = UiScopeKt.openMeguvizUi(this);
        setContentView(ui.getRoot());
        // Java 必须使用 String key 重载（ViewKey 为 Kotlin value class，JVM 方法名带混淆后缀）
        ViewRef<TextView> title = ui.getScope().text("title", new FrameLayout.LayoutParams(-1, -2));
        title.bind(Properties.INSTANCE.plainText()).submit("Updated");
        // 1.2.3 新增的 Properties.alpha() / enabled() / contentDescription()、
        // AndroidUiBinding.open / openFrameDriver、RegistrySnapshot.install 与
        // RestorationSnapshot.fromBundle 均带 @JvmStatic，Java 可直接静态调用。
    }
}
```

`String` key `@JvmOverloads` 重载只在内部包装 `ViewKey` 后委托原方法，与 `ViewKey("title")` 零额外分配等价且共享同一父容器命名域冲突校验；Java 侧可省略末尾 `configure`（若传 lambda 需返回 `Unit.INSTANCE`），并由 `integration/compile-fixtures/positive-java/JavaConsumer.java` 长期锁定 `javac` 编译门禁。

## 场景选型与快路径速览

| 需求 | 推荐写法（快路径） | 不推荐写法 |
| --- | --- | --- |
| 挂载常见原生控件 | `scope.text("id", params)` / `edit` / `button` / `image` / `linear` / `frame` | 再包一层 `mountText` / `mountButton` 工具函数 |
| 高频展示属性更新 | 一次 `ref.bind(Properties.plainText()/textColor()/visibility()/alpha()/enabled()/contentDescription())` + 多次 `binding.submit(v)` | 每帧手写 `scheduler.submitState(slot) { view.text = v }`（每次分配闭包） |
| 后台线程刷新 UI | `session.submitStateAsync(slot, token::isCurrent) { ... }` | 循环 `Handler.post` 产生 N 次主线程派发 |
| 因果保次交互 | `session.click`、`Properties.checked()`、`scheduler.submitBatch(op1, op2)` | 把点击/焦点放入可合并状态通道导致丢失次数 |
| 复用 `WindowSession` 帧通道 | `AndroidUiBinding.open(window, root)` / `openFrameDriver(window, root)`（`1.2.3`） | 在已有窗口会话下另建孤立 `ChoreographerFrameDriver` |
| 状态保存与表现恢复 | 业务模型自存 + `ViewRestoration`（`register` / `registerAll`）恢复焦点/选区/滚动 | 指望 UI 快照恢复 `EditText` 文本 |

> 完整 9 组反模式对照见 [迁移对照与排障](../.agents/skills/meguviz-ui/references/migration-patterns.md#2-常见误区与推荐写法对照) 与 [性能调优](performance/tuning.md)。

## 四条关键约定

1. **主线程独占**：`UiSession` 的构造、挂载、属性提交、释放和 `close()` 都必须在 Android 主线程调用，否则抛出 `IllegalStateException("UI operation requires the main thread")`。后台只做纯模型计算，或通过 `submitStateAsync` / `submitCommandAsync` / `requestClose()` 安全通信。
2. **`session.close()` 与逆序关闭**：未使用 `openMeguvizUi()` 时必须在宿主销毁时调用 `session.close()`；组合 `WindowSession` 时须先关 binding 再关窗口会话（详见 [03 · 生命周期与关闭](quickstart/03-lifecycle-and-close.md)）。
3. **不要使用 `WeakHashMap<View, Binding>`**：绑定、注册句柄间接强引用 `View`，作为 value 放入以 `View` 为 key 的 `WeakHashMap` 会造成内存泄漏，应交给 `UiSession` / `onRelease` 管理。
4. **状态恢复边界**：`ViewRestoration` 只管焦点、选区与滚动；文本与业务模型由应用先恢复（详见 [05 · 状态保存与恢复](quickstart/05-restoration.md)）。

## 五步跑通

1. [01 · 添加依赖](quickstart/01-add-dependency.md) —— `meguviz-bom:1.2.0`、工具链要求与模块坐标选择。
2. [02 · 显示第一屏](quickstart/02-first-screen.md) —— `openMeguvizUi()` 与显式 `UiSession` 挂载、绑定属性。
3. [03 · 生命周期与关闭](quickstart/03-lifecycle-and-close.md) —— 主线程约束、`close()`、`detach` / `reattach` 与内存管理注意。
4. [04 · 状态与命令](quickstart/04-state-and-commands.md) —— `PropertyBinding` 零闭包快路径、`UiScheduler`、批次与异步提交。
5. [05 · 状态保存与恢复](quickstart/05-restoration.md) —— `ViewRestoration` 与 `Bundle`。

## 常见报错速查

| 报错 | 通常原因 | 处理 |
| --- | --- | --- |
| `UI operation requires the main thread` | 在非主线程调用会话 API | 切回主线程，或使用 `submit*Async` |
| `Session is not active` | 会话已 `close`、`detach` 或调度器 `FAULTED` / `CLOSED` | 检查生命周期与 `session.scheduler.state` |
| `Duplicate key in parent: <key>` | 同一父容器下重复 `ViewKey` | 换 key 或先 `session.release(ref)` |
| `Property already owned: <id>` | 同一 View 上重复绑定同一属性 id | 先 `binding.close()` 或换 id |
| `Conflicting visual property owner` | 与 Lumen / Drawable 背景或动画保留槽冲突 | 明确归属；前景叠加改用 Drawable `bindRecipeForeground` |
| `View reference released` | 引用已随节点/会话释放 | 不要跨释放持有 `ViewRef` |
| `Binding closed` | 绑定已关闭仍提交 | 重新绑定 |

完整异常目录见 [异常消息目录](troubleshooting/error-catalog.md) 与 [常见问题 FAQ](troubleshooting/faq.md)。

## 下一步

- [示例索引](examples.md)：查看 `samples/` 下的完整示例工程。
- [核心合同](contracts.md)、[调度与帧驱动](guides/scheduler.md)、[属性绑定](guides/properties.md)。
- 可选扩展与桥接见 [可选桥边界](bridges.md) 与 [P2 可选能力](p2.md)。
