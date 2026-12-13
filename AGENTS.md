# AGENTS.md

TVLink 是仅支持 Android 的 YunOS 电视／盒子局域网控制客户端，基于 `com.yunos.tvhelper` v5.2.2 协议逆向原创实现。产品行为以 [docs/spec.md](docs/spec.md) 为唯一事实来源，模块边界与不变式以 [docs/architecture.md](docs/architecture.md) 为准。

## 文档地图

只在下表范围内维护文档；新建文档文件按 C 级变更先确认再创建。已接受的 ADR 不改写，只追加新 ADR 取代。

| 文档 | 类别 | 读者 | 回答的问题 |
|---|---|---|---|
| [README.md](README.md) | 操作指南 | 使用者 / 开发者 | 项目目的、支持功能、最小构建运行命令与使用方式 |
| [docs/spec.md](docs/spec.md) | 参考 | 开发者 / 验收 | 产品场景（S1–S16）、外部接口、数据格式、权限与非目标 |
| [docs/architecture.md](docs/architecture.md) | 原理说明 | 开发者 | 五模块职责、依赖方向、系统不变式与隐藏知识归属 |
| `docs/adr/0001`–`0007` | 原理说明（ADR） | 开发者 | 不可逆的架构与迁移决策（[0001](docs/adr/0001-io-threading-model.md)、[0002](docs/adr/0002-new-code-location.md)、[0003](docs/adr/0003-reusable-code.md)、[0004](docs/adr/0004-data-migration.md)、[0005](docs/adr/0005-kmp-and-ui-stack.md)、[0006](docs/adr/0006-acceptance-test-isolation.md)、[0007](docs/adr/0007-shared-domain-logic.md)） |
| [docs/kmp-refactor.md](docs/kmp-refactor.md) | 迁移记录 | 开发者 / Agent | KMP 迁移步骤、验收证据与接续状态 |
| [docs/re/README.md](docs/re/README.md)（含 `01`、`02`、`04`、`05`） | 参考 | 协议维护者 | 原版 APK（v5.2.2）的线协议报文、版本门限与反编译出处 |
| [docs/history/device-validation-2026-07.md](docs/history/device-validation-2026-07.md) | 参考 | 协议维护者 | 有日期的真机实测结果、端口校准与固件差异 |
| [AGENTS.md](AGENTS.md) | Agent 上下文 | AI Agent | 模块布局、验证命令、脚本工具、变更分级、编码与 UI 约束、常见陷阱 |

## 模块布局

仓库只有五个 Gradle 模块（见 [settings.gradle.kts](settings.gradle.kts)）：

- `clients/android/` — `:androidApp`（Android 宿主：`MainActivity`、`TvLinkHost`、`TvLinkHostViewModel`、权限与平台服务）
- `core/protocol/` — `:protocol`（IDC/IB 线协议编解码与阻塞传输）
- `core/connection/` — `:connection`（DeviceLink：发现、选台、通道寿命、有效路由）
- `core/application/` — `:application`（AppControl 串行回合、统一快照、产品契约与全部领域所有者）
- `acceptance/` — `:acceptance`（平台替身 + 回环电视的产品级验收，仅经 `createApp`/`TvLinkApp`）

`:protocol`、`:connection`、`:application`、`:acceptance` 为单 Android target KMP 模块。三个核心库在 `commonMain` 放共享契约与业务实现，在 `androidMain` 放平台装配、锁与 Socket 实现。纯逻辑测试放 `commonTest`，真实平台测试与独立验收放 `androidHostTest`，均由 `:module:testAndroidHostTest` 执行。`:androidApp` 本地单测为 `:androidApp:testDebugUnitTest`。`:application` 对 `:connection`、`:protocol` 使用 `implementation`，宿主与验收不可见二者。

## 构建、检查与工具

环境固定 **JDK 17**、**Android SDK Platform 37.2**、**Build Tools 37.0.0**；Python 工具仅用标准库（3.9+，CI 使用 3.15）。Windows 使用 `gradlew.bat`，Unix 使用 `./gradlew`。

### 按变更选择检查

| 改动范围 | 最小反馈命令 |
|---|---|
| `:protocol` 编解码 / 传输 / 探活 | `./gradlew :protocol:testAndroidHostTest` |
| `:connection` 发现 / 选台 / 重连 / 路由 | `./gradlew :connection:testAndroidHostTest` |
| `:application` 回合 / 快照 / 领域逻辑 | `./gradlew :application:testAndroidHostTest` |
| 产品路径 / 外部契约 / 装配 | `./gradlew :acceptance:testAndroidHostTest` |
| `:androidApp` UI / ViewModel / 平台服务 | `./gradlew :androidApp:testDebugUnitTest :androidApp:assembleDebug` |
| 模块依赖 / 公开边界 / 跨模块任务 | `./gradlew check :androidApp:assembleDebug` |
| `scripts/` 开发者脚本 | `python -m unittest discover -s scripts/tests -v` |

### 架构与契约检查（定义在 [build.gradle.kts](build.gradle.kts)）

- `checkArchitecture`：校验五模块依赖图，扫描核心库 `commonMain` 和 `commonTest` 的平台包引用及常见 JVM 隐式依赖。文本检查无法证明其他平台可编译。
- `checkTargetArchitecture`：禁止新源码导入旧包前缀与 `org.jetbrains.compose`，禁止 Host/AppControl 构造 `SocketDiscovery` / `WifiIdentityTracker` / `productionDiscoveryInput`，并核对 `:androidApp` 的 `debugRuntimeClasspath` 仅含目标模块。源码 import 检查不保证识别任意全限定名绕路，真实边界由编译用例把守。
- `checkDomainContracts`：在各消费者真实编译 classpath 上执行 29 项正反编译 fixture（仅接入全量 `check`）。

### 本地脚本与 Git 钩子

- 首次克隆启用 Git 钩子：`git config --local core.hooksPath .githooks`（Unix 另执行 `chmod +x .githooks/pre-commit .githooks/pre-push`）。`pre-commit` 要求暂存的 Kotlin 文件与工作副本一致，并按变更模块运行 `ktlintCheck`、`checkArchitecture`、`checkTargetArchitecture`；`pre-push` 对齐 CI 全量运行 `scripts/tests`、`./gradlew check :androidApp:assembleDebug`。
- 单模块串行验证：`python -m scripts.verify <module> --offline --consumer acceptance:testAndroidHostTest`。依次执行 `ktlintFormat`、`:<module>:check` 与消费者任务，首次失败即停，完整日志写入 `build/verification/<module>/`；它不能替代最终全量 `check :androidApp:assembleDebug`。
- 批量文本替换可用 `scripts.source_edit.replace_exact(path, before, after, expected_count=1)`（匹配数不符时拒绝写入，多文件非事务，修改后仍须检查 diff）。

## 实现约束与陷阱

- **单一实现与平台抽象**：每个职责只保留单一实现，不为单变体抽取转发层或通用 Socket 基类。平台能力优先通过接口注入，`expect`/`actual` 仅用于缺少公共接口的极小原语（[ADR 0005](docs/adr/0005-kmp-and-ui-stack.md)）。
- **阻塞 I/O 与线程模型**：遵循 [ADR 0001](docs/adr/0001-io-threading-model.md) 的 reader 线程 + 每连接稳态单线程 FIFO（握手与 IB 保活例外），所有 Socket I/O 禁止在 Android 主线程执行。
- **回合、生命周期与关闭**：遵循 [docs/architecture.md](docs/architecture.md) 不变式——状态变更留在串行回合并在回合末统一发布快照，动作核对选台与会话身份，关闭时立即停止连接与在途任务并在 5 秒截止内完成历史尾写。不引入全局事件总线、通用 `OwnerPool` 或过度防御的多层对账协议。
- **并发与资源生命周期**：协程体内自比对外部 `Job` 字段时使用 `CoroutineStart.LAZY` 先赋值再 `start()`（或直接读 `CoroutineScope.isActive`）；取消路径在当前回合同步清理状态，不依赖可能未启动协程的 `finally`；删除缓存文件或释放共享资源前先排空在途读租约，待所有读句柄关闭后再删除。
- **跨模块与协作**：修改前通读受影响路径的完整函数与测试；同一 Gradle 模块有多名子代理编辑时，等全部编辑完成后再运行该模块 Gradle 任务。若变更需要读取另一模块内部状态、加旁路或新增协调层，停止打补丁并按 C 级重开契约。
- **测试纪律**：模块测试使用真实 `ControlLoop` 而不以恒通过 fake 替代回合守卫，不把可控替身通过当作真实回环通过，断言公开可观察行为而非私有实现；真回环 Socket 测试桩先记录请求再写响应，下一步动作前等待客户端状态结算或 TCP 对端关闭，不用固定 `advance()` / `Thread.sleep()` 赌异步 IO 完成；`awaitCondition` 类超时断言附带关键状态快照（`view`、`notices`、`received` 等）；改动线程、协程、Socket 或测试桩时，做同类模式全仓排查并以 `--rerun` 多轮压测（首败即停保留测试报告），不凭单次通过判断无竞态。
- **UI 固定约束（`:androidApp`）**：连接后固定 3 Tab（遥控／投屏／更多；截屏／应用／设置收进更多）；青色 seed `#0E7490`，跟随系统深浅色，遥控 Tab 恒深；使用系统字体、不做动态取色；不引入 `navigation-compose`、`material3-adaptive`、`material-icons-extended`，图标沿用 `AppIcons` 本地 Material Symbols Rounded 向量。
- **协议证据陷阱**：`tools/` 是 `.gitignore` 忽略的本地研究目录，不是构建依赖；旧 Go/Python 工具注释曾存在 IB 魔数十六进制转写错误，协议事实一律以 [docs/re/README.md](docs/re/README.md) 与 [docs/history/device-validation-2026-07.md](docs/history/device-validation-2026-07.md) 为准。

## 变更分级与工作纪律

- **A 级（任务内、不改契约）**：直接执行，跑对应最小反馈命令验证。
- **B 级（任务内破坏性变更）**：可执行，交付时写明变更契约、影响模块与验证方式。
- **C 级（跨模块、改公共契约或新建文档地图外文件）**：先提方案（含影响范围、验证与迁移步骤），确认后再执行；遇到影响契约、数据、安全或不可逆操作的阻塞型未决问题时同样先确认。
- **默认删除，不留仓内兼容**：新实现替代旧实现时，同次变更改全仓调用方并删除旧实现、测试、配置与死代码；仅外部调用方、历史数据或分阶段过渡在边界保留兼容并标 `COMPAT(<到期条件>): <原因>`。
- **检查与范围守恒**：修根因而不靠删除、跳过或削弱测试/lint/架构检查过关；顺带发现的无关问题只在交付回复中指出，不混入本次修改。
- **按需独立审查**：日常 A 级修改由当前代理自检；B/C 级或复杂改动按需新开独立上下文（审查子代理或 `codex_review`），仅基于任务目标、相关契约、实际 diff 与验证证据复核。
