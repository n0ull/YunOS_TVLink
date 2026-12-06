# 重设计切片计划

- 输入：[规格](../spec.md)、验收测试（`:acceptance`）、[盘点](inventory.md)。
- 目标架构：[架构](../architecture.md)。
- 工作方式：在 `redesign` 分支原地替换（[ADR 0002](../adr/0002-new-code-location.md)）。每个切片是纵向的：从用户入口打通到存储或电视，结束时该切片的验收测试通过，`checkTargetArchitecture` 通过。

## 切片原则

- 按场景切，不按层切：每个切片至少打通一条用户路径。
- 按能独立验收的用户路径排前置；一个切片只引入一个主要反馈点。
- 先核心后边缘；先单通道后双通道。
- 不为未来切片预留接口；下一片需要时再改。
- 每个切片结束删除被替代的旧代码及其测试、配置和文档。
- **暂缓项的统一口径（切片 1 起）**：按“不修改旧代码、R6 整体删除”的任务规则，`MainActivity` 改接、桌面删除、运行时依赖退出图、`commonMain` 迁移与真实设备冒烟统一推迟到 R6。因此切片 2–9 的完成门禁只要求本片验收场景在 JVM/回环层通过（验收测试、所属模块测试、架构检查、APK 组装），Host 页面随切片增补但入口不可达；“纵向打通到用户入口”的完整验证在 R6 集中补。各切片状态行沿用此口径，不再逐片重复推迟说明；R6 清单以切片 1 状态行为准。

## 切片

### 切片 1：S1 发现设备 + 最小选台握手

- **场景**：S1 发现设备（含停止、mDNS 失败回退、重新搜索清空、IDC 与 mDNS 都不可用时经 IB 发现并标注「遥控扫描」）；最小验证“点击候选 → 握手一个真实通道 → 断开 → 忽略旧结果”；重设计分支的 `MainActivity` 从首片起就走新路径。
- **模块**：Protocol（IDC 登录/探测最小帧、IB `probeIbHello` 单次 HELLO）、DeviceLink（`Discovery`、`LanAddress`、Wi-Fi 失效通知、选台与 IDC 最小会话、只读 `ControlAccess`、单调时钟接口、关闭结果）、AppControl（`AppSnapshot`、提示、设备页导航、`ControlLoop`、同一单调时钟与关闭汇总）、Host（`DevicePickerScreen`、`MulticastLock`、`MainActivity` 改接新入口）、Acceptance（产品契约迁入 `:application`；harness 留在 `:acceptance`）。
- **隐藏知识**：mDNS 只认 answer 段 PTR 且 owner 为本服务；压缩名 128 跳上限；SRV/A 必须匹配实例/主机；TXT 实例级优先；`sourceIp` 与 `ip` 分离；500ms 轮询；子网 Long 算术与就近窗口；`epoch`/`scanId` 世代；`start()` 清空、`stop()` 保留；正常路径 `shutdown()` 而非 `shutdownNow()`；候选合并优先级与 256 上限；IB 探测只做一次 HELLO、不建立完整会话；Wi-Fi 失效由 Host 观察、DeviceLink 发布一次、AppControl 处理；`MulticastLock`；`localLanAddress` 的接口选择；关闭入口先停监听再停会话。
- **测试入口**：只有两个——可控的发现输入；能延迟握手应答的回环电视（选 `127.0.0.1`，临时端口经正常 `createApp` 的 `ConnectionPorts` 注入）。Android 实机冒烟验证组播和真实 Wi-Fi。
- **完成标准**：
  - S1 的验收测试（含 IB-only 发现）通过；
  - 最小握手冒烟通过：候选有效时建立 IDC、断开后旧结果不复活；
  - 最小关闭路径通过：`app.close()` 先封住操作入口并撤销旧会话的写许可，再停发现监听与连接，最后等待资源释放并汇总结果；
  - `.\gradlew.bat :androidApp:dependencies --configuration debugRuntimeClasspath` 核对完整运行时依赖，不只看直接依赖；
  - `:acceptance` 的实际测试任务名已确认；只要求 S1 范围通过，同时记录全量套件结果（其余场景仍因未实现失败，属预期）；
  - `:androidApp:assembleDebug` 通过，且 `MainActivity` 在重设计分支进入新路径；
  - 桌面模块与 `desktopMain`/`desktopTest` 在首片删除，Android 构建与检查一次收口；
  - 过渡期构建范围按下方清单落实；
  - `checkTargetArchitecture` 通过；
  - 在真实 Wi-Fi 上手动完成一次搜索、停止和点击；
  - 首片结束时列出全量验收套件中仍待实现的场景。
- **前置**：无。这是最简单且完整的用户路径，用来最早验证 UI↔应用↔设备↔平台边界。
- **状态**：[ ] 部分完成（本片代码范围已实现并通过下列验证，但未达到本节“完成标准”的全部条目，`[x]` 待 R6 收口后补）。已验证：S1 验收测试（5 项，含 IB-only 标注）、回环最小握手冒烟（含断开后迟到结果丢弃）、`checkTargetArchitecture`、`checkArchitecture`、受影响模块 `ktlintCheck`/`detekt`、`:androidApp:assembleDebug`，新包 `Mdns`/`LanAddress`/`Discovery`/IB 探测与 IDC 帧均有单测。复审后已修复：握手结果在同一控制回合内校验并发布（断开/换台抢先时旧 CONNECTED 不再生效）、关闭先封口再等待扫描与握手实际退出且并发重复调用共享同一报告、按实际 Wi-Fi 地址与前缀扫描且同网络重复回调不使候选失效、发现快照在回合内读取且 mDNS 按报文来源替换旧卡、点卡到握手再断开的完整回环路径与 IB-only 卡提示。因任务规则“不修改旧代码”与本计划的冲突，以下条目明确推迟到 R6 整体删除旧代码时一并收口：`MainActivity` 改接新路径、桌面模块与 `desktopMain`/`desktopTest` 删除、旧模块退出 APK 运行时依赖图、产品契约迁入 `commonMain` 与验收任务改名（`testDebugUnitTest`，对应未决问题仍待确认）、`checkDomainContracts` 的 Android 正反例迁移；`checkTargetArchitecture` 的桌面/完整运行时图核对随之推迟，现以显式过渡 allowlist 约束。另：真实 Wi-Fi 手动搜索/停止/点击未验证（无真机证据）；全量验收中 S6「启动前失效」一测的通过为空通过（本片无历史恢复，不能作网络处理证据）；`PlatformServices.clock` 已注入但本片无消费方，首个消费方为后续切片的重试截止。全量验收套件其余待实现场景：S2（仅手动 IP 字面量校验已前置实现）、S3、S4、S5、S6、S7–S16。

#### 首片的过渡期构建范围

- **替换的旧入口**：`clients/android/.../MainActivity.kt` 不再进入旧 `:shared` 的 `AppViewModel`/`App`；改为 `:androidApp` 中的新入口。调用旧 `AppStore` 的旧 `:shared` 入口及其测试同步删除或迁移。
- **`:application` 生产产物**：从首片起只包含新入口（`TvLinkApp`、`AppSnapshot`、`createApp`、`ControlLoop`、`MonotonicClock`/`CloseReport` 等）及其实际依赖。旧 `AppStore` 及其 `api` 导出的 Apps/History/Screenshot 接口从生产源码移除（git 历史保留）。`:application` 不再通过 `api` 或 `implementation` 把旧实现带进消费方的运行时依赖。
- **退出新 APK 依赖图**：`:desktopApp`（删除）；旧 `:shared` UI；`:application` 的旧生产面。
- **仍参与构建、但独立检查**：`:apps`、`:history`、`:screenshot`、`:remote`、`:cast` 等旧功能模块继续在 `settings.gradle.kts` 中由各自测试任务单独运行，直到对应切片；它们不再被 `:application` 生产产物依赖。退出时点：
  - 切片 4a：`:history`；
  - 切片 7：`:screenshot`；
  - 切片 8：`:cast`；
  - 切片 9：`:apps`；
  - 遥控相关：切片 5。
- **白名单范围**：`checkTargetArchitecture` 从首片起约束 `:androidApp` 与 `:acceptance` 的直接依赖、新源码文件的 import，并核对 `:androidApp` 的完整运行时依赖；不把仍待迁移的旧模块算作违规。旧模块列在过渡 allowlist 中，按上表退出。
- **可见性检查**：`checkDomainContracts` 迁移为 Android 调用方编译的正反例：正例验证界面能读取公开状态；反例验证界面不能绕过入口直接操作业务对象。

### 切片 2：S2 + S4（IDC）+ S14 连接信息 + 提示/关闭反馈

- **场景**：S2 手动 IP；S4 的 IDC 通道状态、断开、重试；S14 当前连接卡；S15 提示标识与确认；S16 关闭截止与反馈。
- **模块**：Protocol（IDC 编解码、传输）、DeviceLink（IDC lane、入站额度）、AppControl（连接回合、带标识的提示、关闭截止与汇总）、Host（手动 IP 输入、连接状态、设置页）。
- **隐藏知识**：16 字节头与登录后 `connKey`；LPString/LPBytes；失步拆连与单帧跳帧；1 MiB 上限；写 FIFO 与双配额；握手 `soTimeout`；`ver=0` 明文；`detect()` 后立即关闭；`selectionId` 单调；目标租约与撤销同锁；连接槽含关闭中连接；IDC 建连单飞；入站 4 帧全局额度；目标校验；关键结果满队即关闭；提示单调 id 与界面确认。
- **完成标准**：S2 的 2 个测试、S4 的 IDC 相关测试通过；S14 连接信息与 S16 关闭截止/反馈用 IDC 单通道验证；S15 提示基础通过；原双通道用例留到切片 3。最小关闭路径已在切片 1，本片补共同截止与界面反馈。S4 断言已按复审区分首连失败（`FIRST_CONNECT_FAILED`）与重试耗尽（`RETRIES_EXHAUSTED`），并保留“首连失败不自动重试”的检查。
- **前置**：切片 1。
- **状态**：[ ] 部分完成（本片代码范围已实现并通过下列验证，双通道部分已由切片 3 补齐，`[x]` 待 R6 收口后补）。已验证：S2 的 2 项、S4 的 IDC 相关项（过期选台重试提示）、S14 的 2 项、S15 的 3 项、S16 关闭与返回的 2 项验收通过；切片 1 的 S1 验收 5 项仍通过；`:protocol`／`:connection`／`:application` 模块测试、受影响模块 ktlint/detekt、`checkTargetArchitecture`、`checkArchitecture`、`:androidApp:assembleDebug` 通过。新增回环单测覆盖登录后 `connKey` 写盖章、写 FIFO 与双配额、写许可在写出时求值、失步拆连、坏登录帧跳帧、`detect()` 后立即关闭、目标租约与撤销同锁、快速连续选台时旧结果不复活（连接槽上限 2 与单个待启动意图由代码强制，槽在会话停止或旧握手清理时释放）、入站 4 帧全局额度计数（保留型观察者随消费切片引入）。验收契约按上文修订：`retry(channel, selectionId)`、提示单调 id 与 `acknowledgeNotice(id)`。未实现并留待后续：IB lane 与双通道 S4 用例（双通道独立、IB-only、首连失败的双通道断言）已由切片 3 实现；S5 自动重连属 4b（本片掉线结算为不可用且无失败分类，手动重试可用）；入站帧的保留型观察者随其消费切片引入，本片只按全局额度计数交付；真实电视冒烟未验证。全量验收套件其余待实现场景：S3、S5、S6、S7–S13（S7 已由切片 3 实现）。

### 切片 3：S7 按键 + IB

- **场景**：S7 按键、IB 连接、版本门限、长按、电源确认、震动；同时验证 S4 的双通道独立与 IB-only。
- **模块**：Protocol（IB 编解码/传输）、DeviceLink（IB lane）、Remote（`RcController` 点击路由）、Host（按键面板、震动适配）。
- **隐藏知识**：IB 下行不校验 checksum；有符号 `sid`；hello/version 解析（统一成已有版本值，Remote 继续用 3.13 门限）；握手顺序 HELLO→MODULEINFO→CHANGETYPE；保活 10s/15s；批次白名单与上限；部分写出即关闭；`RcKey` 三元组；`needIb313`；down/up 同批；8 个 writer 预算；震动绕过系统触摸反馈开关。
- **完成标准**：S7 的 5 个测试通过；S4 的双通道独立与 IB-only 测试通过；S14/S16 的双通道用例通过。
- **状态**：[ ] 部分完成（本片代码范围已实现并通过下列验证，真实电视冒烟与 `MainActivity` 改接等统一推迟项仍待 R6 按切片 1 状态行口径收口后补 `[x]`）。已验证：S7 的 5 项验收通过（IB down/up、IDC 回退、3.13 门限回退、500ms/100ms 长按只重复方向与音量、电源二次确认）；S4 双通道独立、IB-only 与首连失败双通道断言通过；S14 的 2 项、S15 的 3 项、S16 的 2 项仍通过；切片 1 的 S1 验收 5 项与 S2 的 2 项仍通过；`:protocol`／`:connection`／`:application` 模块测试、受影响模块 ktlint/detekt、`checkTargetArchitecture`、`checkArchitecture`、`:androidApp:assembleDebug` 通过。新增回环单测覆盖 IB 握手顺序（HELLO→MODULEINFO→CHANGETYPE `[32]`）与有符号 sid、批次白名单与上限、部分写出即关闭、零帧撤销不关会话、队列上限、双 lane 独立连接与 IB-only、IB 首连不自动重试与手动重试恢复、过期选台重试不拨号、8 个 IB writer 预算、已建立 IB 掉线结算、IDC click 的 `connKey` 盖章与双通道关闭结算。隐藏知识落地：IB 下行不校验 checksum、`parseVer` 进已有整数版本域（`3.29`→329；单数字小版本按分量进位，`3.2`→302，与 inventory 记载口径一致，旧代码 `padEnd` 的 320 与该记载不符，本片取记载口径）、10s 后每 15s 保活且不走写队列、物理按键的 down/up 分开发送而电源确认用同一批次、长按截止时刻锚定按下时刻（不随协程启动漂移）、震动由 Host 以 `Vibrator` 直振绕过系统触摸反馈开关。验收脚本修正（断言不变）：版本门限测试的 `ibVersion` 改为连接前经 `connect` 配置注入（HELLO 已在握手时交换，连接后改字段不改变已建立会话的版本）；harness `advance()` 在虚拟时间推进后以 1ms 轮次停泊到回环记录静默（上限 50 轮），让回环 IO 线程完成记录（与既有 `awaitCondition` 同理由）。未实现并留待后续：S5 自动重连属 4b（本片已建立会话掉线结算为不可用且无失败分类，手动重试可用）；S8 连续输入属切片 5；S3 历史属 4a。真实电视冒烟未验证。全量验收套件其余待实现场景：S3、S5、S6、S8–S13。
- **前置**：切片 2。

### 切片 4a：S3 历史

- **场景**：S3 历史与冷启动。
- **模块**：History（`schema=2` 存储）、AppControl（启动恢复、唯一记录转发）、Host（设置页历史卡、AtomicFile）。
- **隐藏知识**：一次性启动恢复资格；唯一记录；IDC 元数据补写沿用同一选台标识；忘记历史后丢弃旧补写；`Properties` 的 ISO-8859-1 与 8192 上限；原子写与回读；关闭尾写；升级/首次保存/回退三个阶段。
- **完成标准**：S3 的全部测试通过；同名文件覆盖行为已验收（旧读取器对 `schema=2` 返回不支持）。
- **前置**：切片 3。

### 切片 4b：S5 掉线与重连

- **场景**：S5。
- **模块**：DeviceLink（统一重试）、AppControl（状态展示）。
- **隐藏知识**：两通道统一 5s→15s×2；手动重试保留 ordinal；等待期重试不增预算；不可用时重试重置预算；连接槽含关闭中；断开取消重试。
- **完成标准**：S5 的全部测试通过。时限断言用可控事件与虚拟时钟；真实 I/O 用例只等待握手/断线/关闭结果，不在 Socket 事件后立即断言。
- **前置**：切片 3。

### 切片 4c：S6 Wi-Fi 变化

- **场景**：S6。
- **模块**：Host（网络身份观察）、DeviceLink（一次失效通知）、AppControl（断开、提示、重扫）。
- **隐藏知识**：按已发布快照断开；清候选、作废旧扫描；不自动恢复上一台；历史保留；启动前失效合并为一次；SSID 可缺失。
- **完成标准**：S6 的全部测试通过。
- **前置**：切片 4a（历史）与 4b（连接状态）。

### 切片 5：S8 触控板、手柄、方向盘

- **场景**：S8。
- **模块**：Remote（`InputSession`）、Host（三个面板）。
- **隐藏知识**：四种模式映射到两种 IB 模式值（`DEFAULT=32`、`JOYSTICK=1`）；`desiredMode` 与已发布模式分离；`modeEpoch` 手势代际；40ms 节流从写入完成起算；按类合并与边沿封段；64 容量按段计；`QUEUE_FULL` 的采样/点击/松手差异；`hasNonNeutralAxes` 只反映最后成功写出的手柄帧；轴映射 0/1/2/5、中心 128、死区 0.10；先排空、再回中、再 `CHANGETYPE`。
- **完成标准**：S8 的 6 个测试通过。
- **前置**：切片 3。

### 切片 6：S9 文本指令 + S13 系统属性

- **场景**：S9、S13。
- **模块**：TextCommand、SystemProperties、Host（文本指令弹窗、设置页属性卡）。
- **隐藏知识**：ASR 模块全名 `com.yunos.tv.asr:etao`；完整会话帧与 150ms；`finish="true"`、`result_code=0`；转义后 64 KiB 上限；超时补发 `record_stop`；SysProp 键校验；单飞 5 秒；`cmdReqID` 与会话匹配。
- **完成标准**：S9、S13 的全部测试通过。只需 IDC 的用例显式使用 `ib = false`；需要双通道的用例注明前置切片 3。
- **前置**：切片 2。

### 切片 7：S11 截屏

- **场景**：S11。
- **模块**：Screenshot、Host（截屏页、图片保存、Android 6–9 写权限）。
- **隐藏知识**：`rcsVersion >= 2100200800` 版本门；会话内请求 ID 不复用；连拍预留；应答可先于 Written；8 MiB 图片预算；最多 2 个读取和 2 组在途截取；保存固定 `ImageRef`；关闭时余额报告；MediaStore `Pictures/TVLink`。
- **完成标准**：S11 的 4 个测试通过。只需 IDC 的用例显式使用 `ib = false`；需要双通道的用例注明前置切片 3。
- **前置**：切片 2。

### 切片 8：S10 投屏

- **场景**：S10。
- **模块**：Cast、Host（投屏页、选媒、SAF、缓存）。
- **隐藏知识**：ddh 端口优先、13520/13521 兜底；`/rate` 整数；不推 `/event` 时轮询、完成即停；严格 `Content-Length`、短正文/超长正文处理；先武装再写；10 秒判死；`setmedia` 四类结果；HTTP 注册表、Range/416、来源 IP、HEAD/404/405/query、写超时；读者租约；2 份内容容量与 `uncertain`；双控制会话；MIME 优先级；缓存清理。
- **完成标准**：S10 的测试通过；另加两项验收：写超时（客户端打开响应后停止读取，服务器在超时后关闭连接并归还读取额度）；IPv6 选台后电视能回拉媒体（URL 使用对应地址族，来源按规范化地址校验）。只需 IDC 的用例显式使用 `ib = false`；需要双通道的用例注明前置切片 3。
- **前置**：切片 2（只需要连接，不依赖历史）。

### 切片 9：S12 应用管理

- **场景**：S12。
- **模块**：Apps、Host（应用管理页）。
- **隐藏知识**：RPM 唤醒→系统信息→分页；requestId 跨页保持；整页拒绝语义；安装结果 2=下载开始；安装状态推送无事件 ID；8 个副作用槽；30 秒卸载令牌。
- **完成标准**：S12 的 6 个测试通过。只需 IDC 的用例显式使用 `ib = false`；需要双通道的用例注明前置切片 3。
- **前置**：切片 2。

### 切片 10：发布条件收口

- **场景**：S14 设置/关于、S15 提示队列、S16 返回与关闭的全量验证。
- **模块**：全部；删除剩余旧模块、旧文档、旧脚本。
- **隐藏知识**：提示队列容量 3 与错误优先；返回键白名单；异步关闭与 5 秒共同截止；历史尾写失败保持立即退出，由宿主在进程仍运行时尽力提示，接受“提示可能不可见”的边界。
- **完成标准**：全部现有和新增验收测试通过；`./gradlew check :androidApp:assembleDebug` 通过；`settings.gradle.kts` 中不再有旧模块；README/AGENTS/architecture 文档同步；真实电视冒烟（连接、按键、截屏、投屏）。
- **前置**：切片 1–9。

## 验收契约修订

切片 1：

- 产品契约移入 `:application` 的 `commonMain`；`:acceptance` 只保留测试替身与 harness（ADR 0006）。
- `createApp` 接收 `PlatformServices`（common 类型），不再接收含 `java.nio.Path` 的 `AcceptanceEnvironment`。
- `PlatformServices` 只加入当期用得到的接口：时钟、可控发现输入、网络事件。
- 设备卡片用 `connect(candidate)`，手动 IP 保留 `connect(ip)`；所有者执行前核对候选标识。

切片 2：

- `retry(channel, selectionId)`；提示改为带单调标识的当前提示 + 队列，界面按标识确认（`acknowledgeNotice(id)`）。
- 快照补齐 S4 首连失败与重试耗尽。

切片 9：

- 快照补齐 S12 模块不支持与仍在等待。

切片 7：

- `saveScreenshot(imageId)`；验收构造一次“预览帧与后台最新帧不同”。

切片 8：

- 选媒以 `MediaSource` + 可分段读取、可关闭的 `MediaInput` 表达，支持复制进度与取消；快照补已复制总量。

所有切片：每个携带标识的动作在所有者执行前核对；验收各构造一次“旧对象与新对象并存”的情况。

## 未决问题

- 首片确认 `:acceptance` 实际使用的 Android KMP 插件与测试任务名。
- `checkDomainContracts` 的替代约束（见下）。

## 架构检查方案

用与现有 `checkArchitecture` 相同的自定义 Gradle 任务模式，新增 `checkTargetArchitecture`：

1. **依赖白名单**：`:protocol` 无项目依赖；`:connection` → `:protocol`；`:application` → `:connection`、`:protocol`；`:androidApp` → `:application`；`:acceptance` → `:application`。白名单从首片起作用于 `:androidApp` 与 `:acceptance` 的直接依赖，以及新源码的 import；仍待迁移的旧模块列在过渡 allowlist 中（见切片 1 的过渡期构建范围）。任何白名单外的项目依赖即失败。
2. **禁止引用旧代码**：扫描新源码的 import，拒绝待删除的旧包前缀与旧模块（例如 `app.tvlink.dongle`、`app.tvlink.provisioning`、`org.jetbrains.compose`、`clients/desktop`）。旧代码删除后，这条规则自然收紧为“只允许新包”。
3. **禁止并行实现**：检查 `desktopMain`/`desktopTest` 目录不存在，`settings.gradle.kts` 不含 `:desktopApp`。
4. **单一入口**：验收模块只能看到 `:application` 的公开 API（Kotlin 编译器的 `internal` 隔离天然保证）。
5. **工具**：复用现有 Gradle + ktlint + detekt，不引入新依赖。

### 现有检查的替代约束（待确认）

- `checkDomainContracts` 依赖 `desktopCompileClasspath` 与 `:shared:compileKotlinDesktop`；桌面删除后必须迁移或替换。迁移时用 Android 调用方重新编译正反例：正例验证界面能读取公开状态；反例验证界面不能绕过入口直接操作业务对象。Gradle 依赖白名单与 Kotlin `internal` 各自只能覆盖其中一部分，两者都要保留。首片一起收口。
- CI 删除桌面 job；验收任务改为实际确认后的 Android 单元测试任务名。
- `checkArchitecture` 的模块白名单按新模块表更新。

## 分支入口与发布条件

**分支入口**：从切片 1 起，`redesign` 分支的 `MainActivity` 就进入新路径；后续切片在这条路径上补齐功能。没有“最后才切默认入口”的步骤。

**发布条件**（末片）：

- 全部现有和新增验收测试通过；
- `./gradlew check :androidApp:assembleDebug` 通过；
- `checkTargetArchitecture` 通过；
- 旧模块已从 `settings.gradle.kts` 与 `:androidApp` 依赖图中移除；
- 至少一台真实电视完成手动冒烟：连接、按键、截屏、投屏。

切片期间的完成标准只要求该切片自己的验收测试；全量要求只用于发布。

## 复盘时机（R5b）

完成切片 1–3（发现+握手、IDC、IB/遥控）后做一次架构复盘：检查模块边界、状态所有权、验收契约是否需要调整。复盘结论写入 ADR 或计划修订，不直接改已通过的验收测试语义。
