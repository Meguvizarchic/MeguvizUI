# 构建、验证与贡献

## 常用命令

Python 3.11+ 用于标准库验证脚本，JDK `17`（Java 字节码目标 `17`）、Gradle `9.9.4`、AGP `9.5.3`、Kotlin `2.5.0`、KSP `2.3.16` 与 Android SDK `37` 配置见 [安装说明](installation.md)。

```sh
# 1. 仅核心与示例（最小构建）
./gradlew verifyHost :samples:standalone:assembleDebugAndroidTest --no-daemon --max-workers=2

# 2. 全桥 + 全量 P2 主机验证（与 .github/workflows/verify.yml CI 同令）
./gradlew -PenableRef=true -PenableAndroid=true -PenableLumen=true -PenableP2=true \
  verifyHost verifyP2 :samples:standalone:assembleDebugAndroidTest --no-daemon --max-workers=2

# 3. 调度器与列表零分配探针、KSP 增量与负例校验、Python 验证脚本单测
./gradlew :ui-core:schedulerProbeV2 --no-daemon --max-workers=2 --no-configuration-cache
./gradlew -PenableRecycler=true :ui-recycler:latestWorkProbe --no-daemon --max-workers=2 --no-configuration-cache
python3 ui-codegen/verification/verify_codegen.py --workspace build/codegen-verify
python3 -m unittest discover -s build-logic/verification -p 'test_*.py' -v

# 4. 发布本地候选 Maven 仓库（build/repo/）
./gradlew publishCandidate --no-daemon --max-workers=2
```

`verifyHost` 实际执行核心合同测试、Android lint、示例构建、发布 AAR 正负编译（含 Kotlin 与 Java `javac` 门禁）、JVM API 基线比较、与已发布 `1.0.0` 的公开描述符超集检查（`verifyLegacyAbi`）与核心依赖边界检查。开启 `-PenableAndroid=true`、`-PenableRef=true` 或 `-PenableLumen=true` 时，全部上游制品（`meguviz-android-*:1.2.0`、`meguviz-ref-core:1.2.0`、`io.github.jichuo1:lumen-engine:1.6.6`）均**直接从 Maven Central 解析（零 JitPack）**。

Windows 可用 `gradlew.bat`；遇到 JDK Unix-domain socket 临时目录问题时，可用 `scripts/gradle-local.ps1`，它仅对当前进程设置工程内临时目录。

## 调度器专项测量

不新增生产或基准依赖；探针直接运行当前编译的正式 `UiScheduler`，使用 JDK `ThreadMXBean` 计数当前线程分配：

```sh
./gradlew :ui-core:schedulerProbe --offline --no-daemon --max-workers=2 --no-configuration-cache
./gradlew :ui-core:schedulerProbeV2 --offline --no-daemon --max-workers=2 --no-configuration-cache
# 可选：-PprobeWarmup=10000 -PprobeIterations=10000
```

[SchedulerProbe.java](../scripts/performance/SchedulerProbe.java) 与 [SchedulerProbeV2.java](../scripts/performance/SchedulerProbeV2.java) 在计量前均会核验 FIFO、合并、公平轮转、重入、故障恢复、关闭清空及 `vararg` 数组外部修改隔离。

### `1.2.3` 调度器架构与自适应要点

- **紧凑列式 `StateTable` + 惰性冷数组 + 1 槽 MRU**：以平行数组取代 `LinkedHashMap<Any, StateEntry>`，消除 `Entry`/`StateEntry` 分配；冷数组（`valueActions`/`payloads`/`revisions`/`abandonedBelow`）按需惰性分配；`drain()` 期间对帧快照 `frameStates` 执行 O(1) `consumeIndex`（立即置空对象引用并保持探测链完整，全排空仅需单次 `Arrays.fill(table, 0)`）；1 槽 MRU 身份缓存加速高频同槽合并。
- **内部零闭包参数化快路径（`submitStateWithValue`）**：`PropertyBinding.submit(value)` 对 `coalescible = true` 属性复用缓存的校验闭包与无捕获 `applyAction`，直接把快照写入 `StateTable.payloads`，消除每次提交的闭包分配。
- **强类型 `CommandQueue` + 惰性批数组**：单命令路径采用强类型 `Array<(() -> Unit)?>`、`Array<(() -> Boolean)?>`，仅在出现 `submitBatch` 时惰性分配批数组，消除 Kotlin `TypeIntrinsics.beforeCheckcastToFunctionOfArity` 在 JDK 17 上的二级接口缓存慢路径；`discardInvalid` 保持逻辑释放 + 一次 O(C) 压实（历史对比数据见 [data/2026-11-08-discard-sweep.csv](performance/data/2026-11-08-discard-sweep.csv)，行为等价由 600 种子随机重入 `DiscardInvalidEquivalenceTest` 锁定）。
- **原语 `IntArray` 分组环、迟滞缩容与 `pause()` 空闲释放**：`GroupTable` 与 `StateIndex` 直接按条目下标建链，消除 `applyState` 每次重查 `groupId()`；纯部分排空直出 `nextStateGroups` 跳过 `LinkedHashSet` 分配；`drain()` 按纯命令 / 纯状态 / 混合分派并外提状态写回；内部表与草稿数组超过容量 `64` 且连续 `64` 帧低载（`< 1/8` 或空载）时自动迟滞缩容回基线（表 `16`、草稿 `32`），`pause()` 与 `close()` 立即释放空闲内存。
- **主线程 VSync Hub、64 位防溢出、保守步长采样与跨线程搭车补投**：`ChoreographerFrameDriver` 在 API 33+ 使用 `postVsyncCallback` 复制 `preferredFrameTimeline.deadlineNanos`（`estimated = false`），并通过按 `Looper` 引用计数的 `MainVsyncHub` 共享同线程 VSync 订阅；`UiScheduler.drain` 使用 64 位饱和差值 `saturatingRemainingNanos` 防止极端时间戳溢出，在默认 `System::nanoTime` 全部路径（含 API < 33 无真实 deadline 帧）且快步长（`< 16 µs`、剩余 `> 256 µs`）下以保守步长（最高 `4`）减少时钟读取；`submitStateAsync` / `submitCommandAsync` 在 `dispatcher.post` 失败回滚时对并发搭车项执行补投；`:ui-core`、`:ui-widgets`、`:ui-recycler`、`:ui-text`、`:ui-android-bridge` 均附带 AGP 9 R8 Full-Mode `consumer-rules.pro`（`:ui-frame-shared` 直接委托 `:ui-core`，复用其规则）。

### `SchedulerProbeV2` 静默主机实测（`1.2.3`）

环境：Linux x86_64 主机、JDK `17` HotSpot、固定堆 `256m`、warmup `2000` / iterations `4000`、`size = 256`（仅用于调度/分配回归，**不外推为真机 ART 表现**）：

| 场景（`size = 256`） | 中位数 (ns) | p95 (ns) | p99 (ns) | 分配 (B/轮) |
| --- | ---: | ---: | ---: | ---: |
| `command-only` | 19,248 | 30,528 | 74,936 | **16** |
| `command-drain` | 4,266 | 11,712 | 15,584 | **0** |
| `state-full` | 37,158 | 72,621 | 144,112 | **16** |
| `state-drain` | 16,323 | 18,899 | 50,773 | **7** |
| `state-reentrant` | 90,449 | 190,757 | 261,783 | 12,320 |
| `state-partial` | 30,142 | 55,409 | 87,898 | **32** |
| `state-coalesce` | 4,683 | 8,222 | 13,214 | **16** |
| `state-batch` | 30,839 | 53,983 | 90,224 | 7,224 |
| `state-discard` | 25,986 | 47,445 | 85,379 | **16** |
| `command-discard` | 9,829 | 13,251 | 30,895 | **16** |
| `command-discard-stale` | 10,950 | 12,054 | 34,042 | **16** |
| `state-async` | 35,111 | 48,369 | 72,873 | **40** |
| `state-async-coalesce` | 13,662 | 14,947 | 36,900 | **40** |

同步对照的 `LatestWorkProbe`（`:ui-recycler:latestWorkProbe`，`storm_size = 2000`、`rounds = 5`）在同一 JDK `17` 静默环境下实测 **owner 与 worker 双端均为 `0 B`**（`owner_alloc_bytes=[0, 0, 0, 0, 0]`、`worker_alloc_bytes=[0, 0, 0, 0, 0]`、`applied=25`）。

## 跨三仓候选联调与 5 阶段 `JointPipelineProbe`

为验证兄弟 runtime 的未发布改动，可把审查并核对 SHA-256 的候选 AAR 提取 `classes.jar` 放入独立目录后运行：

```sh
./gradlew -PenableAndroid=true -PruntimeCandidateClasses=/absolute/path/to/classes.jar \
  :ui-android-bridge:testRuntimeCandidate --offline --no-daemon --no-configuration-cache
```

同时提供 `MeguvizDrawable` core 候选（及可选 `meguviz-android` 桥候选）时，可运行跨三仓 5 阶段联合主机探针 [JointPipelineProbe.java](../scripts/performance/JointPipelineProbe.java)：

```sh
./gradlew -PenableAndroid=true \
  -PruntimeCandidateClasses=/absolute/path/to/android-runtime/classes.jar \
  -PdrawableCandidateJar=/absolute/path/to/meguviz-drawable-core.jar \
  -PdrawableBridgeClasses=/absolute/path/to/meguviz-drawable-android-bridge/classes.jar \
  :ui-android-bridge:jointPipelineProbe --offline --no-daemon --no-configuration-cache
# 可选：-PjointProbeWarmup=2000 -PjointProbeRounds=4000 -PjointProbeMaxBytesPerFrame=...
```

该探针依次校验真实候选类加载来源、阶段 1（`FlightCache` 单飞合并、预建 `READY` 票复用与取消隔离）、阶段 2（API 33+ `FrameTick` deadline 传递、`budgetSource` 缓存与 `androidResourceAuthority` 令牌身份复用）、阶段 3（多通道异步突发与内存裁剪）、阶段 4（`MeguvizDrawable` Android 桥周期门禁）与阶段 5（8 槽 × 4,000 轮稳态联合帧）。当前三仓联动静默主机实测：**`12,145 checks passed`**，`joint_steady` 中位 **`2,835 ns`（`2.84 µs/frame`）**、`p95 = 5,170 ns`、`p99 = 9,742 ns`、**`136 B/frame`**。该探针不向任何库的生产依赖添加兄弟库，单库用户无需运行。

## 桥接层热路径与改动记录

### 会话与 Android 桥热路径（2026-11-10 起，保持公开签名兼容）

| 改动 | 位置 | 做法 |
| --- | --- | --- |
| 帧来源标签缓存与请求槽复用 | `FrameRequestSlot` / `AndroidFrameDriver` / `AndroidWindowFrameDriver` | 缓存 `"<owner>:<FrameTick.budgetSource()>"`，仅在上游标签变化时重建；两驱动共用单票据槽 |
| 帧序号不装箱 | `AndroidFrameDriver.lastFrameSequence` | 内部原始 `long` 记录，只读 getter 按需装箱 |
| 上游资源令牌按身份稳定 | `androidResourceAuthority` | 资源与主题均未失效时 `capture` 返回同一 `ResourceState.Token` |
| 会话绑定令牌与校验闭包复用 | `UiSession.token` / `PropertyBinding` | 捕获身份全部未变时复用 `BindingToken` 与有效性闭包 |
| 派发器复用与 owner 检查 | `UiSession` / `AndroidUiBinding` | 构造期缓存 owner 线程身份直比；3 参 `UiSession` 复用 `window.dispatcher()` 消除重复主 `Handler` |
| 节点无装箱查找 | `UiSession` | 节点表采用 `LongSparseArray<Node>`，`ViewRef.get()` / `token()` 各只查一次，`close()` 逆序经重入安全 `CleanupChain` 释放 |

历史模拟器参考（arm64 模拟器、非 debuggable `speed` 预编译、5 组交替 × 30 轮中位数，调度器列式重构前）：`UiSession.assertOwner` `6.7 → 0.5 ns`、上游 `capture` `45 ns / 72 B → 36 ns / 0 B`、取绑定令牌（上游资源域）`144 ns / 154 B → 78 ns / 0 B`、`ViewRef.get()` `16.7 ns / 9.6 B → 12.3 ns / 0 B`；其中属性更新队列剩余开销已在后续列式 `UiScheduler` 与 `PropertyBinding` `submitStateWithValue` 零闭包快路径中进一步压缩。

设备用例（`ui-android-bridge/src/androidTest/.../BridgeInstrumentation.kt`）运行方式：

```sh
./gradlew :ui-android-bridge:connectedDebugAndroidTest \
  -PenableAndroid=true --offline --dependency-verification=off -I <临时 init 脚本>

adb shell am instrument -w -e probe true -e probeRounds 30 -e probeWarmup 60 \
  io.github.jichuo1.meguviz.ui.android.test/io.github.jichuo1.meguviz.ui.android.BridgeInstrumentation
```

### Java 挂载人因修正（`ParentScope` `String` key 重载）

`ViewKey` 是 Kotlin value class，原 `ParentScope` 挂载方法在 JVM 上带混淆后缀（如 `text-p42mYIk`），Java 源码无法调用。`ParentScope` 为 `view` / `text` / `edit` / `button` / `image` / `linear` / `frame` 均提供了带 `@JvmOverloads` 的 `String` key 重载（无对象分配，纯委托给 `ViewKey` 重载），并由 `integration/compile-fixtures/positive-java/JavaConsumer.java` 在 `verifyHost` 中以 `javac` 持续验证。

## 验证边界与本地源码联调

报告生成在各模块 `build/` 及根目录 `build/reports/`，不提交设备标识或运行回执。`api/*.txt` 描述当前公开 JVM 签名；与 `1.0.0` 的二进制兼容另由 `api/legacy/1.0.0/` 检查（`verifyLegacyAbi`，仅覆盖公开 JVM 描述符而不包含行为兼容）。新增发布版本后用 `python3 build-logic/verification/legacy_abi.py generate --root . --version <版本> --artifacts-dir <Maven 布局的制品目录>` 生成对应基线；确需移除成员时，在 `api/legacy/<版本>/allowed-removals.txt` 中逐行注明理由并经评审后才可提交。

- **适用范围说明**：文中的 JDK `17` 主机探针与模拟器对比受 HotSpot 逃逸分析与模拟环境影响，仅用于调度/分配回归分析，不能直接外推为物理真机的 ART 帧耗时；`verifyDevice` 与 `verifyReleaseCandidate` 需要物理设备及独立验收证据。已完成的设备验证主要覆盖 API 37 范围，API 27 / 29、完整无障碍、OEM 兼容性及具体业务负载表现仍需在目标设备上实测确认。

### 可选桥 profile 的本地源码联调

`ui-android-bridge` / `ui-lumen-bridge` / `ui-ref-bridge` 由 `-PenableAndroid=true` / `-PenableLumen=true` / `-PenableRef=true` 引入，`verifyHost` 只在对应开关打开时验证它们。三座桥的上游制品（`meguviz-android-*:1.2.0`、`meguviz-ref-core:1.2.0`、`io.github.jichuo1:lumen-engine:1.6.6`）均已发布到 Maven Central，无需 JitPack。

若需要在本机联调尚未发布到 Central 的本地上游源码改动，可借助 `mavenLocal()` 与临时 init 脚本覆盖依赖解析（不要修改仓库配置文件）：

```sh
# 1) 把本地修改后的上游制品发布到 mavenLocal（MeguvizAndroid 或 MeguvizRef 仓库内）
./gradlew :android-runtime:publishReleasePublicationToMavenLocal \
          :android-window:publishReleasePublicationToMavenLocal
# 2) 把 ui-core 发布到 mavenLocal（本仓库内）
./gradlew :ui-core:publishReleasePublicationToMavenLocal
# 3) 用临时 init 脚本把 mavenLocal 注入 settings 级仓库并关闭依赖校验
./gradlew :ui-android-bridge:testDebugUnitTest :ui-android-bridge:assembleRelease :ui-android-bridge:lintDebug \
    -PenableAndroid=true --offline --dependency-verification=off -I <临时 init 脚本>
```

临时 init 脚本内容为：

```kotlin
settingsEvaluated { dependencyResolutionManagement.repositories.mavenLocal() }
```

- 该方式仅用于验证「本机构建的上游 + 当前源码」，由于绕过了正式发布校验，需配合 `--dependency-verification=off`，不得替代正式发布的校验与回归验证。
- 联调本地 [MeguvizRef](https://github.com/Meguvizarchic/MeguvizRef) 改动时，在 MeguvizRef 检出中执行 `./gradlew :ref-core:publishLibraryPublicationToMavenLocal --offline` 即可向 `mavenLocal()` 写入测试制品。

## 维护规则

依赖版本固定在版本目录、锁文件和校验元数据中。常规构建不使用 `--write-locks` 或 `--write-verification-metadata`；更新依赖时应审查实际坐标、来源、许可证与哈希。API 变化需审查 `api/` 基线及正负编译案例，不应仅为消除失败自动更新基线。

仅提交源码、构建配置、公共文档与通用测试夹具。凭据、签名、真实业务数据、本机路径、设备记录和内部工程材料保留在公开仓库之外。提交信息使用 Conventional Commits。

构建工具链与可选上游版本受已审查的兼容性及精确制品合同约束，因此仅在对应版本声明处抑制新版本提示；AGP 的定点抑制只表示有意固定工具链，不关闭其他 lint、类型、依赖完整性或哈希检查。

[返回文档目录](README.md)
