# ADR 0006：验收测试的隔离与运行方式

- 状态：已接受
- 日期：2026-12-06

## 背景

验收测试必须只看到外部接口，不能看到实现内部（Kotlin 的 `internal` 在同一模块的测试源集里可见）。新实现是 KMP、只有 `androidTarget`；现有 `:acceptance` 是纯 JVM 模块，并且暂时承载外部契约。现有契约还有两个 KMP 障碍：`AcceptanceEnvironment` 暴露 Java `Path`，选媒替身用一个 `ByteArray` 表示整份媒体，无法表达流式复制、进度和取消。

## 考虑过的方案

1. **`:acceptance` 保持独立模块，改为 Android 单元测试模块**：依赖 `:application`；产品契约放在 `:application` 的 `commonMain`；测试替身与 harness 留在 `:acceptance`；命令 `./gradlew :acceptance:testDebugUnitTest`。
2. **验收测试并入 `:application` 的 `androidUnitTest`**：配置最少，但测试能看到 `internal`，隔离性弱。
3. **给 `:application` 增加 `jvm` target 供验收测试使用**：违背“只留 `androidTarget`”。

## 决策

采用方案 1。

## 后果

- 单条命令：`./gradlew :acceptance:testDebugUnitTest`；切片 1 需确认实际的 Gradle 插件与任务名（Android KMP 插件与 `com.android.library` 的任务命名可能不同）。若只运行 Android 本地单测，普通 Android Library 已足够。
- `:application` 的 `commonMain` 只放产品可见契约与动作/状态：
  - `TvLinkApp`、`AppSnapshot`、值类型与动作；
  - `PlatformServices` 按切片逐步加入，全部使用 common Kotlin 类型，不出现 `java.nio.Path`。切片 1 只需要时钟、可控发现输入与网络事件；选媒、存储、图片保存、触觉在对应功能切片（7、8 等）需要时再加入。
- 媒体以可分段读取、可关闭的来源表达：`MediaSource(displayName, mimeType, size?)` + `open(): MediaInput`（`read`/`close`），由 Android 一侧接收系统选媒结果，Cast 只消费该来源。该接口在投屏切片引入，不在切片 1。
- `:acceptance` 保留 `Host`、`Lan`、假时钟、假存储等测试替身；`Path`、`ByteArray` 只出现在替身内部。
- 测试中的电视从正常 `createApp` 路径接入：
  - 发现输入是可控的测试实现，实现与生产相同的发现接口；
  - 电视是回环 Socket 上的测试服务器，并能延迟握手应答。回环用例直接选 `127.0.0.1` 作为目标地址；`ConnectionPorts` 只覆盖端口，测试服务器的临时端口经它传入。仅注入端口、目标仍是夹具 IP 时会连错地址。
  - 真实 I/O 的用例只等待明确的握手、断线或关闭结果，不在 Socket 事件后立刻用 `runCurrent()` 断言状态。
  - 重试时限（S5 的 5 秒/15 秒边界）用可控事件与虚拟时钟验证，保留现有精确断言。
  - 不在测试里直接调用通道内部方法。断开后迟到结果不复活，由这条正常路径验证。
  - Android 实机冒烟另外验证组播和真实 Wi-Fi。
- `:acceptance` 不需要 Android 设备或 Robolectric：测试只调用纯 Kotlin/JVM 代码。
- CI 的验收任务从 `:acceptance:test` 改为实际确认后的任务名。
- 方案 2 被放弃：隔离性是验收测试的核心价值，不能靠约定。
