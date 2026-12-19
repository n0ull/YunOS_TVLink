# AGENTS.md

TVLink 是 Android 上的 YunOS 电视和盒子遥控客户端。

- 改功能先按[页面查场景和测试](docs/spec.md#1-导航与操作)。改 UI 时同时核对[交互与视觉规则](DESIGN.md)，从[控件与图标](DESIGN.md#改界面从哪里开始)定位实现。
- 改模块边界、状态归属或并发逻辑先读[架构说明](docs/architecture.md)。查报文或机型差异时从[协议索引](docs/re/README.md)定位证据。
- 构建与发布见 [Android 环境](README.md#开发与构建)和[本机签名与 GitHub 发布](README.md#正式版签名与发布)。验证改动见[按变更选择检查](#按变更选择检查)。

## 变更分级与工作纪律

- **A 级（任务内、不改契约）**：直接执行，跑对应最小反馈命令验证。
- **B 级（任务内破坏性变更）**：可执行，交付时写明变更契约、影响模块与验证方式。
- **C 级（跨模块、改公共契约或新建文档地图外文件）**：先提方案（含影响范围、验证与迁移步骤），确认后再执行；遇到影响契约、数据、安全或不可逆操作的阻塞型未决问题时同样先确认。

修改前通读受影响路径的完整函数和测试。同一 Gradle 模块有多名子代理编辑时，等全部编辑完成再运行该模块的 Gradle 任务。若需要读取另一模块的内部状态、加旁路或新增协调层，停止打补丁，按 C 级重新讨论契约。

- **默认删除，不留仓内兼容**：新实现替代旧实现时，同次变更改全仓调用方并删除旧实现、测试、配置与死代码；仅外部调用方、历史数据或分阶段过渡在边界保留兼容并标 `COMPAT(<到期条件>): <原因>`。
- **检查与范围守恒**：修根因而不靠删除、跳过或削弱测试/lint/架构检查过关；顺带发现的无关问题只在交付回复中指出，不混入本次修改。
- **按需独立审查**：日常 A 级修改由当前代理自检；B/C 级或复杂改动按需新开独立上下文（审查子代理或 `codex_review`），仅基于任务目标、相关契约、实际 diff 与验证证据复核。

## 模块布局

[五个模块](settings.gradle.kts)中，三个核心库和 `:acceptance` 都是仅有 Android 目标的 KMP 模块。共享规则放 `commonMain`，平台实现放 `androidMain`。宿主与验收只经 `createApp` 和 `TvLinkApp` 使用应用。`:application` 以 `implementation` 引用连接和协议，二者对宿主与验收不可见。

## 构建、检查与工具

Windows 用 `gradlew.bat`，Unix 用 `./gradlew`。核心库的主机测试同时运行 `commonTest` 与 `androidHostTest`，独立验收放在 `androidHostTest`。Python 仅用标准库，最低 3.9，CI 使用 3.15。

### 按变更选择检查

| 改动范围 | 目录 | 最小反馈命令 |
|---|---|---|
| `:androidApp` 界面、生命周期、权限与平台服务 | `clients/android/` | `./gradlew :androidApp:testDebugUnitTest :androidApp:assembleDebug` |
| `:application` 动作、快照与各功能的业务规则 | `core/application/` | `./gradlew :application:testAndroidHostTest` |
| `:connection` 设备发现、选台、通道与重连 | `core/connection/` | `./gradlew :connection:testAndroidHostTest` |
| `:protocol` 编解码、传输与探活 | `core/protocol/` | `./gradlew :protocol:testAndroidHostTest` |
| `:acceptance` 产品行为、外部契约与装配 | `acceptance/` | `./gradlew :acceptance:testAndroidHostTest` |
| 模块依赖、公开边界或跨模块任务 | 全仓 | `./gradlew check :androidApp:assembleDebug` |
| 开发者脚本 | `scripts/` | `python -m unittest discover -s scripts/tests -v` |
| 仅文档 | [文档地图](#文档地图) | `git diff --check`，核对链接及相关场景、命令、实现或决策依据 |

### 检查失败时

- [架构检查](build.gradle.kts)中，`checkArchitecture` 查模块依赖和共享源码的平台引用，`checkTargetArchitecture` 查旧包、Compose 依赖、平台装配和调试版运行依赖。文本扫描无法证明跨平台可编译。全量 `check` 的 `checkDomainContracts` 在消费者真实编译环境中验证公开边界。
- CI 的 `Show test failures and Gradle test totals` 提供失败断言和堆栈。下载同次运行的 `test-report` 或 `code-quality-report` 查看完整报告。

### 本地脚本与 Git 钩子

- 首次克隆用 `git config --local core.hooksPath .githooks` 启用钩子。Unix 另执行 `chmod +x .githooks/pre-commit .githooks/pre-push`。[提交前](.githooks/pre-commit)要求暂存的 Kotlin 文件与工作副本一致，检查格式与架构。[推送前](.githooks/pre-push)运行 Python 测试、全量 `check` 和调试版构建。
- `python -m scripts.verify <module> --offline --consumer acceptance:testAndroidHostTest` 会先格式化，再检查模块与消费者。首败即停，日志见 `build/verification/<module>/`。跨模块改动仍需全量检查。
- 批量替换可用 [replace_exact](scripts/source_edit.py)。匹配数不符时拒绝写入，多文件操作没有事务保证，完成后核对 diff。

## 实现约束与陷阱

### 改界面

保留「遥控」「投屏」「设置」三个主标签和[返回规则](docs/spec.md#s16-关闭与返回)。图标用本地 Material Symbols Rounded 向量，不引入 `navigation-compose`、`material3-adaptive`、`material-icons-extended`。

### 改共享逻辑和平台能力

- **单一实现与平台抽象**：每个职责只保留单一实现，不为单变体抽取转发层或通用 Socket 基类。平台能力优先通过接口注入，`expect`/`actual` 仅用于缺少公共接口的极小原语（[ADR 0005](docs/adr/0005-kmp-and-ui-stack.md)）。
- 业务状态在串行回合内更新，回合末统一发布快照。动作核对选台与会话身份。关闭时立即停止连接与在途任务，在 [S16](docs/spec.md#s16-关闭与返回) 的共同期限内完成历史尾写。
- 不引入全局事件总线、通用 `OwnerPool` 或过度防御的多层对账协议。
- **阻塞 I/O 与线程模型**：遵循 [ADR 0001](docs/adr/0001-io-threading-model.md) 的 reader 线程 + 每连接稳态单线程 FIFO（握手与 IB 保活例外），所有 Socket I/O 禁止在 Android 主线程执行。
- **协议证据陷阱**：`tools/` 是 `.gitignore` 忽略的本地研究目录，不是构建依赖；旧 Go/Python 工具注释曾存在 IB 魔数十六进制转写错误，协议事实一律以 [docs/re/README.md](docs/re/README.md) 与 [docs/history/device-validation-2026-07.md](docs/history/device-validation-2026-07.md) 为准。

### 改并发和资源释放

- 协程需要与外部 `Job` 字段比较自身身份时，用 `CoroutineStart.LAZY` 先赋值再 `start()`。只需判断是否仍在运行时，直接读 `CoroutineScope.isActive`。
- 取消时在当前回合同步清理状态。协程可能还没启动，不能依赖它的 `finally`。
- 删除缓存或释放共享资源前，停止接受新读取，等已有读取全部结束、句柄全部关闭。

### 验证异步行为

- 断言公开可观察行为。模块测试使用真实 `ControlLoop`，不以恒通过的替身代替回合守卫。替身测试和真实回环测试分别报告。
- 回环 Socket 测试桩先记录请求再写响应。等客户端状态更新或 TCP 对端关闭后再做下一步，不能靠固定 `advance()` 或 `Thread.sleep()` 猜测 I/O 进度。
- `awaitCondition` 等等待超时时，附上 `view`、`notices`、`received` 等关键状态。
- 改动线程、协程、Socket 或测试桩时，全仓排查同类模式并用 `--rerun` 多轮压测。首败即停，保留报告。单次通过不能排除竞态。

## 文档地图

只在下表范围内维护文档。新建文档文件按 C 级变更先确认再创建。按变更内容决定是否更新，修改日期由 Git 记录。

| 文档 | 生命周期 | 何时更新、核对什么 |
|---|---|---|
| [README.md](README.md) | 现行指南 | 功能、截图、构建或签名流程变化时，核对 Android 宿主、Gradle、[CI](.github/workflows/build.yml) 和[发布工作流](.github/workflows/release.yml) |
| [docs/spec.md](docs/spec.md) | 现行产品规格 | 用户可观察行为、数据或权限变化时，对照对应场景、验收用例和平台实现 |
| [DESIGN.md](DESIGN.md) | 现行界面设计 | 改跨页面交互、视觉规则或图标资源时，核对产品规格和代表性界面。单页流程只维护在产品规格里 |
| [docs/architecture.md](docs/architecture.md) | 现行架构 | 模块依赖、装配、状态归属或不变式变化时，对照模块配置、实现和架构检查 |
| [AGENTS.md](AGENTS.md) | 现行工程约定 | 工具、检查或协作流程变化时，对照脚本、钩子和 CI |
| [docs/re](docs/re/README.md) | 协议参考 | 获得新的报文或反编译证据时，更新对应主题并标明来源与适用范围 |
| [docs/adr](docs/adr/) | 决策记录 | 已接受的 ADR 保留原文。变更决策时追加 ADR，注明取代哪一条，并同步现行文档 |
| [docs/history](docs/history/device-validation-2026-07.md) | 历史证据 | 有新真机证据时按日期、设备和固件记录，纠正旧判断时保留原始观察 |
| 临时计划、交接记录 | 随任务结束 | 任务结束时把仍有效的约束、决定和证据归入文档地图中对应的文档，删除临时文件和指向它的现行链接 |

### 如何判断一条说明是否仍然适用

1. **先分清依据。** 规格描述应有行为，代码和测试说明当前实现及已验证范围。发现冲突时先查对应场景、提交和决策。需求不明确时记录差异并确认，不能靠改规格消除测试失败。
2. **随变更核对。** 改交互、导航或错误反馈时，核对场景编号、验收断言与实际界面。纯视觉调整沿用行为约束。构建或脚本改动同时检查 README、本页和 CI 的命令。
3. **按读者需要写。** 正文讲读者要作的决定、理由和容易误判的后果。可以在使用处简述关键前提，完整规则只维护一份。避免逐行复述代码或复制整张表。
4. **提交前检查引用。** 移动路径、删除文件或改标题时，全仓搜索旧引用，逐一核对相对路径、大小写和章节锚点。文档提交与代码提交都适用。持久文本（文档、提交信息、评审意见、issue）引用名称而不是位置：写符号名、配置项、文件名或标题锚点；锁定历史时用含完整 commit SHA 的永久链接，逐字日志和已归档记录保留原样。

### 决策索引

- [0001 线程与 FIFO](docs/adr/0001-io-threading-model.md)、[0004 历史数据](docs/adr/0004-data-migration.md)、[0005 KMP 与 UI](docs/adr/0005-kmp-and-ui-stack.md) 解释当前实现的关键取舍。
- [0006 验收隔离](docs/adr/0006-acceptance-test-isolation.md) 的产品入口隔离仍有效。[0007 共享业务实现](docs/adr/0007-shared-domain-logic.md) 仅取代其中对 `:application/commonMain` 只放产品契约的限制。实际验收命令见[按变更选择检查](#按变更选择检查)。
- [0002 原地替换](docs/adr/0002-new-code-location.md) 和 [0003 代码复用](docs/adr/0003-reusable-code.md) 记录已完成的重设计。原文引用的[切片计划](https://github.com/n0ull/YunOS_TVLink/blob/eb1219a66b2d6a431daf8e5e3d9b671fd8dd393d/docs/redesign/plan.md)和[旧实现盘点](https://github.com/n0ull/YunOS_TVLink/blob/eb1219a66b2d6a431daf8e5e3d9b671fd8dd393d/docs/redesign/inventory.md)仅在 Git 历史中保留。
