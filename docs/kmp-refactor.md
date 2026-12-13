# TVLink KMP 迁移计划与接续记录

分支 `kmp-refactor` · 规划基线 `88f2d14932c0f747ba04608fa146e4644cb29384` · 2026-12-13

## 接手时先读这里

**当前进度**　K0–K6 已落地，K7 的 Windows 自动化验收通过。Android 入口向共享逻辑注入平台能力，UI 通过 `TvLinkApp` 提交动作、观察 `AppSnapshot`。文末记录了测试对照、Detekt 分析限制和待实测项。

**交付目标**　保持 Android 用户可观察行为、线协议、存储格式与产品入口稳定。让协议字节处理、连接决策和应用业务规则能在不创建 Android 对象或 JVM Socket 的情况下执行。未来平台负责实现自身 I/O、系统能力、UI 和装配，复用同一份规则与测试。

**接续步骤**

1. 读 [AGENTS.md](../AGENTS.md)、本节和文末的执行记录。运行 `git branch --show-current`、`git rev-parse HEAD`、`git status --short`、`git diff --stat` 和 `git diff --cached --stat`。核对未跟踪文件与任务归属，保留已有用户改动。
2. 以最近一次验收记录为起点，对照实际 diff 和测试报告。若换了会话，先核对旧任务是否仍在写，再分派。模型说“完成”或文件已经移动都不能代替验收。
3. 选择第一个前置条件已满足且未通过的步骤。只加载相关规格、完整函数、调用方和测试。每次开始、受阻、验收或准备切换上下文时，由协调者更新本文。没有上次对话也应能继续。
4. 发生冲突时以 [产品规格](spec.md)、[架构不变式](architecture.md) 和已接受 ADR 为准。本文记录迁移方案与证据，不改产品需求。

### 已确认的 C 级方案

- 保持现有五模块、单 Android target、AndroidX Compose 宿主与独立回环验收。当前仅为其他平台准备边界，不增加 iOS、桌面宿主、测试专用 target、共享 UI 或新网络框架。见 [ADR 0005](adr/0005-kmp-and-ui-stack.md)。
- 允许调整三个核心库的源集依赖、跨库 Kotlin 类型及其全部仓内调用方，补强构建检查和共享测试。保持 `createApp(PlatformServices): TvLinkApp`、`AppSnapshot`、宿主和验收的可见性。对外产品契约、历史数据格式、权限或线程模型若需改变，单独提案。
- [ADR 0007](adr/0007-shared-domain-logic.md) 允许 `:application/commonMain` 承载内部业务实现。[ADR 0006](adr/0006-acceptance-test-isolation.md) 的验收隔离要求继续有效。
- K1 至 K7 各自保持可编译、可验收。跨模块签名和消费端在同一步原子迁移。沿用 [ADR 0002](adr/0002-new-code-location.md) 的原地替换原则。回退以最近验收通过的 Git 变更为单位，先保护用户改动，不保留双实现、运行时切换开关或并行数据格式。

## 迁移前的基线

三个核心库共 11,129 行生产 Kotlin 源码，其中 `commonMain` 1,252 行，含注释和空行。行数用于定位工作量。验收看共享代码是否实际决定生产行为，以及是否有可运行的测试。

| 模块 | commonMain / androidMain 行数 | 原有限制 | 迁移后的职责 |
|---|---:|---|---|
| `:protocol` | 265 / 1,628 | 两个 Codec 把字节规则、`ByteBuffer` 和流读取放在一起。写出结果嵌在 Transport 内 | 共享帧头与报文体规则、类型化写结果。Android 保留流、连接、线程、FIFO 和实际写出 |
| `:connection` | 130 / 1,996 | `ChannelWriters` 的句柄引用 Transport 嵌套类型。`Discovery` 和 `DeviceSelection` 混合状态、锁与网络 | 共享事件、会话身份、入队与重试规则、发现合并和路由判断。Android 负责调用网络、管理句柄与并发 |
| `:application` | 857 / 6,253 | 共享代码主要为 `Contract.kt` 和 `NoticeQueue.kt`。业务对象直接要求 JVM `ControlLoop` | 共享领域决策、状态、快照构造和生命周期规则。Android 完成锁、系统适配和入口装配 |
| `:androidApp` / `:acceptance` | 不计入 | 两个消费者都只依赖 `:application` | 保持原有边界。前者提供平台能力与 UI，后者通过正式入口、平台替身和真回环验证 |

### 给下一个平台留什么接口

| 能力 | 共享层依赖什么 | 新平台要补什么 |
|---|---|---|
| 应用入口与执行 | 继续用 [PlatformServices](../core/application/src/commonMain/kotlin/app/tvlink/app/Contract.kt)、单调时钟、调度器和有回合守卫的同步执行能力 | 由各平台的 `createApp` 组装。提供串行互斥、禁止嵌套、当前回合校验和回合结束处理。禁止用恒通过的测试守卫 |
| 网络与发现 | 现有 `WifiObservation`、`DiscoveryInput`、候选与路由值。由 DeviceLink 持有唯一有效 Wi-Fi 身份 | 宿主提供系统网络观测。连接模块装配 mDNS、子网扫描、接口地址解析和拨号。保持生产发现入口在 DeviceLink |
| IDC / IB | 编解码只接收字节和值。上层消费写出准入、会话事件、可撤销句柄和真实写出结果 | 实现对应通道的连接、读写、截止、关闭与结算。保留两种协议的差异，避免通用 Socket 基类 |
| 历史、图片、媒体 | 沿用 `HistoryStorage`、`ScreenshotImages`、`MediaPicker`、`MediaInput`、`CastCache` | 实现历史落盘、图片解码和保存、选媒、分段读写和关闭。路径、URI、Bitmap 留在适配端 |
| 投屏与交互 | 领域决定会话、播放、Range、授权地址和读租约寿命。宿主注入震动与版本 | 平台负责不可猜 ID、监听和关闭 HTTP 连接、写超时、实际文件回收、权限与本机界面 |

设计时从真实调用点提取最小能力。已有函数参数可表达的行为沿用函数参数。模块内部优先 `internal`，跨库仅公开必要的值与能力。保持 `:application → :connection + :protocol` 和 `:connection → :protocol` 的 `implementation` 边界。宿主、验收都不获得下层类型。不要为每个类增加同名接口或为单一实现添加转发模块。

## 执行顺序

`K1 → K2 → K3` 先打通一条真实业务路径。K4 和 K5 按依赖展开，K6 收拢装配，K7 独立验收。每个编号内的子项可单独交付。若子项变更跨库签名，当前所有调用方和测试必须一起更新。

### K0　恢复可重复的基线

在未改动源码的 `88f2d14`，Windows 进程临时使用 JDK 17.0.2，执行 `.\gradlew.bat --offline check :androidApp:assembleDebug`。`:connection` 共 63 项，1 项失败。全量检查中止，不能引用早先 433 项通过的旧报告作为当前结论。

- 首败为 [IdcModuleSlice6Test](../core/connection/src/androidHostTest/kotlin/app/tvlink/link/IdcModuleSlice6Test.kt) 的 `moduleDirectoryOverflowFaultsTheSession`。测试电视写完第 65 个模块的通知，重新获取输出流准备 flush 时抛出 `java.net.SocketException: Socket is closed`，尚未执行断线断言。
- 同一次发送复用同一个流，避免重新取流与对端断开竞争。对照 [DeviceSelection](../core/connection/src/commonMain/kotlin/app/tvlink/link/DeviceSelection.kt) 同时验证 64 个模块时会话仍有效、第 65 个触发断线。IB 重连用例改为等待虚拟时钟登记重试后再推进时间。
- 首败 XML 已备份至本机 `build/verification/k0-first-failure/`。模块上限用例原报告 SHA-256 为 `925049FDCBC622EF6F15319B1E272EE3D1E53C16FCB2EA65FF7EB3143126AFFC`。
- **验收**　目标用例、连接模块和涉及的回环套件分层多轮重跑，首次失败即停并保留报告。全量检查和 Debug 组装成功后再写入可比较的测试基线。

### K1　先证明共享测试会被执行

- 核对 [gradle.properties](../gradle.properties) 的 `kotlin.mpp.applyDefaultHierarchyTemplate=false` 和各模块手工设置的源集依赖。先用 `:application` 试点，确认 `commonTest` 能看到 `commonMain`，且 Android host test 确实编译和执行共享测试。按实际依赖图补足缺少的边，避免重复声明。
- 将现有 `NoticeQueueTest` 原样迁入 `commonTest`，先验证 S15 的容量、合并、错误优先和过期确认。通过后把同样的配置用于其余两个库。纯测试引入所需的 `kotlin.test`，协程测试依赖按用处放置。
- 收紧 [根构建检查](../build.gradle.kts)。原先 `checkArchitecture` 只查 `android.*`、`java.*` 导入，`checkTargetArchitecture` 的应用装配限制只识别 `androidMain`。让共享生产和测试源码均受适用的检查，覆盖 `javax`、常见 JVM 专用 API、Compose、全限定名及共享层装配旁路。保留所有原有编译约束。
- **验收**　指定 `NoticeQueueTest` 重跑，测试 XML 中确认与迁移前相同的 6 个用例。验证违规样例确实被拒绝、合法样例通过。记录实际可用的公共元数据编译任务及执行结果，若任务跳过或不存在，明确记录证据缺口。

### K2　解除三层之间的具体依赖

1. **协议。** 从 `IdcTransport.WriteResult`、`IbTransport.WriteResult` 移出两组独立的共享值类型。分别保留未写、结果不确定、已写时间，以及 IB 队列满、部分写出的帧数和失败原因。真实结算仍归 Transport。提取 S13 用到的长度前缀、UTF-8 和 IDC 请求／应答字节逻辑。
2. **连接。** [ChannelWriters.kt](../core/connection/src/commonMain/kotlin/app/tvlink/link/ChannelWriters.kt) 共享准入、句柄、模块身份、事件和过滤器，使用 Kotlin 公共原子变量。保持撤销、释放、IB 最多 8 个在途写和过期会话处理。把相应依赖移到使用它的源集，检查实际消费者 classpath。
3. **应用。** 复用 `:connection` 已有的 `ControlAccess.turn`。在 `:application` 内让共享业务能要求真实 `requireTurn()`，具体锁和回合末钩子由现有 [ControlLoop](../core/application/src/androidMain/kotlin/app/tvlink/app/ControlLoop.kt) 执行。现有 `ContractAdapters` 保持产品与内部类型的边界。
4. **验收**　验证撤销先于首次写、部分写后失败、重复释放、断连清队列、换台后的旧回调和嵌套回合。运行三库测试、回环验收及全量编译契约。不得用布尔成功值替代写出结果，也不得把入队当成已发送。

### K3　首条完整路径选 S13 系统属性查询

沿 `TvLinkApp.queryProperty → SysPropService → DeviceSelection → IdcTransport → 回环电视 → AppSnapshot.property` 验证整条路径。[SysPropService](../core/application/src/commonMain/kotlin/app/tvlink/app/SysPropService.kt) 使用函数注入写帧与监听能力，范围小，并能暴露跨层依赖。

- 共享层执行键校验、单请求限制、选台与会话匹配、请求编号、写出与回复共同的 5 秒预算、断线取消和结果更新。保留 1,024 字节 UTF-8 上限，加入多字节边界、NUL、空值和迟到应答。Android 处理真实流和锁。
- 对照 `IdcCodecTest`、`AsrSysPropServiceTest`、`ControlLoopTest` 和 [AppsSettingsLifecycleAcceptanceTest](../acceptance/src/androidHostTest/kotlin/app/tvlink/acceptance/AppsSettingsLifecycleAcceptanceTest.kt)。纯规则进入共享测试，依赖真实回合和回环的用例保留在 Android host test。
- **验收**　合法键收到电视值，非法键零发包，超时显示未确认，旧选台／旧会话／旧编号无法完成新请求。通过实际入口验证回合末快照。若需要读取其他模块内部状态或另加协调层，暂停该路径，重新评估接口并记录决定。

### K4　完成协议和连接的共享规则

| 顺序 | 改动和保留项 | 必须证明 |
|---|---|---|
| K4a 协议 | 迁移剩余 IDC／IB 帧头、帧体、版本解析、命令工厂。流读取器在 Android 读取固定头，调用共享校验，长度合法后才分配并读体。调整嵌套 `FrameReader` 的所有调用点 | 用 [协议记录](re/README.md) 和 [实测结果](history/device-validation-2026-07.md) 对照独立固定字节样本。覆盖大小端、分片、粘包、截断、超限、空体。IDC 失步断线、完整坏体跳帧。IB 下行允许保留位与校验均为零 |
| K4b 发现 S1、S2、S6 | 提取候选合并、扫描世代、Wi-Fi 身份变化、子网窗口和地址判断。保留平台锁、网卡枚举、组播与探测 | 停止后旧回调无效但卡片可选，重新搜索清空，mDNS 失败可降级，IPv6 zone、SSID 缺失、网络切换只触发一次失效与重扫 |
| K4c 选台 S4、S5 | 分离通道状态转移、重试预算、模块实例、有效路由决策与建连、定时器、并发撤销 | 双通道独立、IB-only、首连失败不重试、掉线后 5 秒再 15 秒、手动重试预算、换台取消、模块上限与旧句柄失效。用可控时钟和真实回环分别验证 |

保留 [ADR 0001](adr/0001-io-threading-model.md) 的专用 reader、每连接稳态单线程 FIFO、握手和 IB 保活例外。禁止主线程 Socket I/O。共享状态只在既有串行回合或其所有者的同步边界内改变。

### K5　按领域迁移应用行为

完成 K3 后先处理 K5a。K5b 至 K5d 依赖相应 K4 类型稳定。每次只让一个写入者编辑 `:application`。每行可再按领域拆开，先锁定旧行为，再移生产代码与对应测试。

| 子项 | 共享决策 | 重点回归 |
|---|---|---|
| K5a 历史 S3、S16 | `HistoryStore` 的冷启动资格、单记录覆盖、补写、忘记、最后写入和共同截止。保留平台持久化与历史文件格式 | 忘记后旧补写不复活，关停只用一份 5 秒预算，失败回传。对照 `HistoryStoreTest`、`HistoryAcceptanceTest` |
| K5b 遥控 S7、S8 | `RcController` 与 `InputSession` 的路由、长按、节流、模式与写出结算 | IB 未知／3.13 边界，500/100 ms 长按，40 ms 节流，单摇杆回中，模式切换先排空，部分写后恢复。跑 `RemoteAcceptanceTest` |
| K5c IDC 领域 S9、S11、S12 | 分次迁移 ASR、截屏、应用管理和 RPM 报文规则。保留系统图片服务和平台 URI 解析所需的适配 | ASR 150 ms 与补停、截屏预览帧身份及预算、卸载确认过期、安装提示、取消后迟到结果。跑对应服务测试、应用管理与截屏回环 |
| K5d 投屏 S10 | 最后处理 `CastFeature`、`CastController` 与 `MediaHttpServer`。分离状态、请求解析、Range 与来源判定。平台保留 Socket、同步原语、缓存文件与写超时 | 复制取消及时释放槽位，慢读者退出后才删文件，换台旧 URL 失效，IPv4/IPv6、GET/HEAD、单区间和错误码、轮询停止、seek 毫秒与确认窗口。跑媒体服务测试与 `CastAndScreenshotAcceptanceTest` |

### K6　把入口装配与业务状态分开

- 最后处理 `AppControl`。把启动、导航、领域协调、设置、提示、快照合成、关闭顺序留在共享层。平台入口负责创建真实回合、DeviceLink 与平台资源，避免让宿主感知协议或在公共 API 中暴露具体实现。
- S14 至 S16 验证版本来自宿主、三个 Tab 和返回逻辑不变、旧提示确认不会误删新提示、同一回合只在末尾刷新快照。相等快照可由 StateFlow 合并，不按通知次数反推回合数。
- 确保在当前回合同步清理取消状态；协程比对自身 Job 时先赋值再启动。先停连接和在途任务，再在共同截止内完成历史尾写。审阅剩余 `androidMain` 文件，逐个说明其平台依赖，发现纯业务判断则继续收回共享层。

### K7　独立验收与退出条件

- [x] 生产入口已调用共享实现，旧调用方同步迁移。S1–S16 的行为与测试范围见 K3–K6 及文末的报告对照。
- [x] 三库的共享测试进入 Android 主机测试。真实锁、文件、Socket 和回合守卫在平台侧测试。验收模块继续只用公开产品入口，回环电视独立实现报文。
- [x] 五模块依赖和宿主运行时图通过检查。原有 25 项编译契约继续生效，新增 4 项验证宿主与验收均不可访问 `IdcChannel` 和 `IbWriterHandle`。
- [x] Windows 全量检查、Debug 组装与涉及并发的重复测试通过。已更新架构说明、ADR 与构建指引。
- [ ] 在连接设备后补 Android 真机冒烟证据。后续增加其他平台时需实际编译、运行及验证设备适配。

## 多模型执行规则

**协调者 Codex** 维护本文件，决定接口与顺序，分配文件，审查实际变更并在 Windows 独立验收。仓内子任务由本地代理执行，WSL OpenCode 参与独立评审。工作者不自行扩大范围、再委派、提交或运行 Gradle。

### 模型选择和上下文

用户当前可用预算按 10 个模型安排。离线桥接器曾列出 13 个名称，[OpenCode 官方目录](https://opencode.ai/zen/v1/models) 与本机离线清单有差异。以下为 2026-12-13 的候选示例，模型 ID 省略 `opencode/`。上限来自目录的 `limit.context`，不代表账号可用性或本轮实测容量。

| 上下文上限（tokens） | 候选 | 规划阶段调用证据与后续分工 |
|---:|---|---|
| 200,000 | `deepseek-v4.1-flash-free`、`mimo-v2.6-flash-free`、`big-pickle` | DeepSeek 已返回协议评审。适合带具体测试的单项任务 |
| 262,144 | `iceman-free`、`nemotron-3.5-lightning-free` | 未试调。可按需做独立小范围复核 |
| 1,048,576 | `hy4-flash-free`、`muse-ember-1.1-free`、`nemotron-3.5-super-vl-free` | Hy4 已返回并发评审。用于跨文件状态和资源寿命核查 |
| 4,194,304 | `subq-savant-1.4-free` | 已返回迁移验收评审。优先留给跨模块依赖、遗漏路径与最终全局复查 |

- 每轮交叉核对 `opencode_models`、官方目录与 [可用性及数据政策](https://opencode.ai/docs/console/models/)。只按任务需要验证候选，记录实际返回、限额或失败。不要用名字相似的模型自动替换，也不默认转入收费服务。规划阶段只在空目录发送通用问题，没有发送仓库源码。
- 仅给任务所需材料。只读权限仍允许读取文件，`write_paths` 只限制写入。对不适合接收项目内容的服务使用脱敏摘要和空目录。排除密钥、本地配置、设备标识、APK 和无关研究目录。
- 小窗口优先提供相关契约、完整函数与测试。大窗口用于交叉检查。预留输出和修复空间，临近上限时先记录已证事实、未决问题和下一步，再用新任务接力。长期状态保存在本文。

### 派单与收回

1. 读 `.agents/skills/codex-coordinator/SKILL.md`。若会话没有挂载 MCP，可通过 `node tools/opencode-bridge/server.mjs` 的 stdio 调用相同工具。桥接目录是本机工具，不作为构建依赖。
2. 先用 `plan` 并行调查，协调者核对结论再冻结接口。实施用 `build`，每次含续跑显式传入逐文件 `write_paths`，包括确需新增的文件。禁止目录和通配符，省略白名单会放开项目写权限。同一模块串行写，跨模块签名修改由单一负责人统筹，其他人只读。先审查现状再安排变更。
3. 短任务用 `opencode_run`，长任务用 `opencode_start_job`，以 `opencode_job_status` 等待或取消。后台任务期间保持同一个桥接进程和 stdin。断开会中止任务，内存中的任务列表也会丢失。原目录成功完成的会话可用 `opencode_resume` 继续，重新指定模型、权限和文件。中断后先核对残留 diff。
4. 工作者交付修改清单、行为差异、证据、未验证项。协调者检查暂存、未暂存及新增文件，重新读受影响函数和测试。复杂改动请独立模型用新上下文审查目标、契约、实际 diff 和验证结果。协调者裁决分歧，修复后重验。禁止以多数票、模型摘要或 `files_changed` 代替检查。

派单时填齐以下内容，模型不需要先前对话。

```text
步骤与基线 | K…，分支，SHA，已确认范围
目标与验收 | 规格场景，输入，预期可观察行为，必须保留的边界
材料与权限 | 必读代码和测试，agent，允许写入的准确文件，禁止修改项
交付与停止 | 返回变更、证据和风险。若需扩大契约或写入范围，停止编辑并报告原因
```

## Windows 验证与交接

使用 JDK 17、SDK Platform 37.2、Build Tools 37.0.0。当前机器默认 Java 为 25，本轮只在子进程切换 JDK。以下从仓库根目录按需运行，离线参数适用于依赖已缓存的环境。每次检查退出码，失败即停。

```powershell
$env:JAVA_HOME = "$HOME/scoop/apps/openjdk17/current"
& "$env:JAVA_HOME/bin/java.exe" -version

# K0 保存首败证据并完成针对性修复后
.\gradlew.bat --offline :connection:testAndroidHostTest --tests 'app.tvlink.link.IdcModuleSlice6Test.moduleDirectoryOverflowFaultsTheSession' --rerun

# K1 核对共享测试发现
.\gradlew.bat --offline :application:testAndroidHostTest --tests 'app.tvlink.app.NoticeQueueTest' --rerun

# 按改动范围选取模块及消费者
.\gradlew.bat --offline :protocol:testAndroidHostTest :connection:testAndroidHostTest
.\gradlew.bat --offline :application:testAndroidHostTest :acceptance:testAndroidHostTest
.\gradlew.bat --offline :androidApp:testDebugUnitTest :androidApp:assembleDebug

# 跨模块、公共边界及收尾
.\gradlew.bat --offline check :androidApp:assembleDebug
git diff --check
```

- 等所有相关编辑结束后再构建。改动线程、协程、Socket 或测试桩时，先全仓排查同类模式，再对目标用例、相关模块和验收任务分别用 `--rerun` 多轮验证。记录成功轮数、首败命令和 XML 路径，修复后重新计数。
- 真回环先记录请求再响应。下一动作前等客户端状态结算或对端关闭。超时带关键状态，禁止固定等待猜测 I/O 完成。替身、回环、真机和其他平台的证据分列。

### 执行记录（由协调者更新）

本轮基于 `kmp-refactor` 的 `88f2d14` 工作区。OpenCode 负责脱敏评审，本地代理分担协议、连接、mDNS、投屏和资源寿命复核。协调者负责共享应用逻辑、装配、跨模块收口、测试修复和最终验收。日志与 XML 为本机构建产物，默认不入库。

| 步骤 | 实施结果 | 验证证据 |
|---|---|---|
| K0 | 隔离副本保留基线源码和回环时序修复 | `build/verification/k0-source/build/verification/` 下目标 3 轮、相关套件 2 轮、`k0-final.log` 全量检查与 Debug 组装通过，基线 433 项 |
| K1 | 三库接入 `commonTest`，增强共享代码检查 | 提示队列 6 项通过。隔离副本中故意加入的 `java.net.Socket()`、`javax.net.SocketFactory`、`System.nanoTime()` 均被拒绝，见 `k7-guard.log` |
| K2–K3 | 写出结果改为 `IdcWriteResult`、`IbWriteResult`，共享层消费通道能力与 `AppTurn` | 属性查询覆盖 UTF-8 边界、过期选台、写入和应答共用截止时间，保留真实回合及产品入口回环验收 |
| K4 | 编解码、mDNS、发现、路由、选台和重试迁入共享层。平台流读取器改为 `IdcFrameReader` 和 `IbFrameReader` | 固定字节、分片、截断、超限、压缩域名及换台测试通过。快速换台改为等三次真实登录请求到达再放行，`k7-select-1..3.log` 均通过 |
| K5 | 历史、遥控、截屏、应用管理、文本指令和投屏决策共享。注册媒体时绑定清理回调，等所有读者退出再删除 | 覆盖获取句柄期间关停、最后一个读者关闭前应用已取消、Range 和 HEAD。保留真实文件和 Socket 测试 |
| K6 | [AndroidApp.kt](../core/application/src/androidMain/kotlin/app/tvlink/app/AndroidApp.kt) 负责注入，[AppControl.kt](../core/application/src/commonMain/kotlin/app/tvlink/app/AppControl.kt) 负责动作、回合和快照 | 宿主、产品入口、历史格式和 UI 保持原样。验收与宿主测试分别为 103 和 17 项 |
| K7 | 五模块测试任务在同一次 Gradle 调用中分别加 `--rerun` | `build/verification/k7-repeat-1.log` 至 `k7-repeat-3.log` 连续通过。下表按各模块最终测试 XML 统计 |
| K7 收尾 | `CastController` 改为内部接口，反向编译断言同步匹配接口不可访问的诊断 | `build/verification/k7-final.log` 中 `check :androidApp:assembleDebug` 成功，29 项编译契约均符合预期。APK 位于 `clients/android/build/outputs/apk/debug/androidApp-debug.apk` |

| 模块 | 迁移前测试 | 迁移后测试 | 其中共享测试 | 迁移后 commonMain / androidMain 行数 |
|---|---:|---:|---:|---:|
| `:protocol` | 65 | 73 | 28 | 948 / 1,007 |
| `:connection` | 63 | 64 | 35 | 1,844 / 395 |
| `:application` | 185 | 192 | 10 | 6,295 / 954 |
| `:acceptance` | 103 | 103 | 0 | — |
| `:androidApp` | 17 | 17 | 0 | — |
| 合计 | 433 | 449 | 73 | 9,087 / 2,356 |

逐模块比对测试名称与出现次数，原有用例无缺失，新增 16 项，失败、错误、跳过均为 0。核心三库共享生产源码占比从 11.3% 增至 79.4%，按 Kotlin 文件含空行和注释统计。

### 新平台接入点与证据边界

- 协议平台层保留阻塞流、握手截止、地址与网卡、读写线程、心跳同步及传输结算。连接平台层提供扫描与 mDNS 收发、拨号、握手线程、时钟和可重入临界区。
- 应用平台层提供入口装配、串行回合、单调时钟、URI 解析、历史 Properties 编解码、文件缓存、HTTP 监听与控制连接。宿主实现系统服务和 UI。新增平台沿这些接入点补齐实现并运行共享测试与该平台集成测试。
- 单 Android 目标下三库的 `compileKotlinMetadata` 均为 `SKIPPED`。源码检查仅能发现已列出的模式，仍需第二个目标实际编译和运行才能验证可移植性。
- `:connection:detektMainAndroid` 成功，但类型分析将两个源集的 `LinkLock` 当成同一模块中的声明，报出 5 条 `expect/actual` 诊断，影响分析精度。详见 `build/verification/k7-detekt.log`。Kotlin 编译通过，提示该类声明特性处于 Beta。未排除源码或关闭规则。
- 本轮 ADB 可用设备数为 0。真机 Wi-Fi、组播、双通道、选媒供片、截屏保存权限和退出待实测。历史固件记录不能充当本轮实测结果。

**交接**　无待收回的写任务。新会话从当前工作区接续，先核对未跟踪的新源集、ADR 与本文件。下一个可执行的设备验证从 S1 的真实网络发现开始。
