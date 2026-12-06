# ADR 0005：KMP 结构与 UI 技术栈

- 状态：已接受
- 日期：2026-12-06

## 背景

产品只面向 Android，但需要保留后续移植的可能。旧实现是 Android + Windows Desktop 双宿主，UI 使用 Compose Multiplatform（CMP）。新规格只要求 Android。已确认的决定：仍使用 Kotlin Multiplatform（KMP），但不再使用 CMP。

## 考虑过的方案

1. **KMP 逻辑库仅 `androidTarget`，Compose 页面放在 `:androidApp`**：`commonMain` 放纯逻辑与状态模型；JVM/Android 专用代码（socket、MediaStore、SAF、震动）在 `androidMain` 或 Android 宿主；AndroidX Compose 在应用模块。
2. **普通 JVM 模块 + Android UI**：结构最简单，但纯逻辑与平台代码混在一起，移植时需要重新拆分。
3. **KMP `androidTarget` + `jvm` target 专供测试**：测试方便，但等于保留一个桌面 target，与“仅 Android”冲突。
4. **KMP 库自带 `:shared` UI 模块（原方案）**：UI 在 KMP 模块的 `androidMain`；对唯一的 Android 消费者多一层模块，收益不明显。

## 决策

采用方案 1。

选择它的理由不是“只有 KMP 才能分离纯逻辑与 Android I/O”（普通 JVM 模块也能做到），也不是“测试 target 必须与桌面发布绑定”（测试专用 JVM target 可以独立存在）。理由更简单：

- 规格已确认使用 KMP；
- Android 本地单元测试足以覆盖验收，不需要第二个 target；
- 额外的 JVM target 会增加需要长期维护的编译与测试配置。

实现时沿用仓库现有的 Android KMP 插件与 `kotlin { android { … } }` 配置；`androidTarget` 是概念上的目标，不是构建文件的写法。

## 后果

- 删除 `:desktopApp`、`clients/desktop`、`desktopMain`/`desktopTest`，移除 Compose Multiplatform 插件与依赖；UI 使用 AndroidX Compose，位于 `:androidApp`。
- `commonMain` 不得引用 `java.net`、`android.*` 或 Compose；这些代码放在 `androidMain` 或 `:androidApp`。
- 平台能力的取舍规则：`expect`/`actual` 只用于**不存在公共接口、且极小的平台原语**（例如获取当前时间戳、平台名称字符串）。任何有实际依赖、需要测试替换、或可能扩展的平台能力（存储、网络状态、选媒、图片保存、触觉、时钟注入等）一律使用**接口 + 依赖注入**，由 `:androidApp`（或测试替身）实现。
- 不为 `expect`/`actual` 建立宽泛的类层次；当接口边界足够时，不使用 `expect`/`actual` 类。
- 未来移植：纯逻辑与状态模型不用重写；UI 和平台适配需要为每个平台重写，并补对应 source set。“只需补源集”是对逻辑层而言，不包括 UI。
- 阻塞式 Socket 的线程模型继续遵循 [ADR 0001](0001-io-threading-model.md)。
- 方案 3 被放弃：一个只为测试存在的 target 会长期制造“第二平台”的维护负担；验收测试改为 Android 单元测试（见 ADR 0006）。
