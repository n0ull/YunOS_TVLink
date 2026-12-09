# 重设计切片计划

验收以[规格](../spec.md)和 `:acceptance` 为准，职责归属见[目标架构](../architecture.md)，旧实现的证据见[盘点](inventory.md)。在 `redesign` 分支按用户场景原地替换。[ADR 0002](../adr/0002-new-code-location.md)

## 切片原则

- 每片通过产品接口打通至少一条能独立验收的用户路径。
- 按用户路径排前置，每片聚焦一个主要反馈点。
- 先核心后边缘；先单通道后双通道。
- 不为未来切片预留接口；下一片需要时再改。
- 切片 1–9 的门禁是本片 JVM/回环验收、所属模块测试、`checkTargetArchitecture` 和 `:androidApp:assembleDebug`。Host 页面随切片增补，Launcher 仍走旧路径。入口改接、旧实现与过渡兼容退出、全量与实机验证集中在 [R6 发布门禁](#r6-发布门禁)。

## 切片

### 切片 1：S1 发现设备 + 最小选台握手

- **场景**覆盖 S1 发现设备、停止、mDNS 失败回退、重新搜索清空及 IB-only「遥控扫描」。点击候选后握手一个真实通道，断开后丢弃旧结果。
- **模块**包括 Protocol 的最小登录和探测帧、DeviceLink 的发现与最小 IDC 会话、AppControl 的控制回合与关闭汇总、Host 的设备页与组播锁，以及 Acceptance 的回环夹具。
- **隐藏知识**：mDNS 只认 answer 段 PTR 且 owner 为本服务；压缩名 128 跳上限；SRV/A 必须匹配实例/主机；TXT 实例级优先；`sourceIp` 与 `ip` 分离；500ms 轮询；子网 Long 算术与就近窗口；`epoch`/`scanId` 世代；`start()` 清空、`stop()` 保留；正常路径 `shutdown()` 而非 `shutdownNow()`；候选合并优先级与 256 上限；IB 探测只做一次 HELLO、不建立完整会话；Wi-Fi 失效由 Host 观察、DeviceLink 发布一次、AppControl 处理；`MulticastLock`；`localLanAddress` 的接口选择；关闭入口先停监听再停会话。
- **测试入口**采用可控发现输入和能延迟握手的回环电视，遵循[装配契约](../architecture.md#依赖方向)。
- **完成标准**包括 S1 验收、最小 IDC 握手和断开后丢弃迟到结果。关闭路径验证 `app.close()` 先封住操作入口并撤销写许可，再停止监听与连接，最终汇总实际释放结果。
- **前置**：无。这是最简单且完整的用户路径，用来最早验证 UI↔应用↔设备↔平台边界。
- **状态** [ ] 部分完成。S1 的 5 项验收、回环握手及迟到结果丢弃、架构检查、受影响模块的 ktlint/detekt 和 APK 组装已通过。`Mdns`、`LanAddress`、`Discovery`、IB 探测与 IDC 帧有单测。复审覆盖了同回合的握手校验与发布、并发关闭共享报告、按 Wi-Fi 前缀扫描、同网络回调去重和 mDNS 按来源替换候选。S6「启动前失效」用例在历史恢复实现前通过，含恢复流程的路径由切片 4c 验证。

### 切片 2：S2 + S4（IDC）+ S14 连接信息 + 提示/关闭反馈

- **场景**：S2 手动 IP；S4 的 IDC 通道状态、断开、重试；S14 当前连接卡；S15 提示标识与确认；S16 关闭截止与反馈。
- **模块**包括 Protocol 的 IDC 编解码和传输、DeviceLink 的 IDC 通道与入站额度、AppControl 的连接回合、带标识的提示和关闭汇总、Host 的手动 IP 与连接状态，以及 Acceptance 的重试和回环夹具。
- **隐藏知识**：16 字节头与登录后 `connKey`；LPString/LPBytes；失步拆连与单帧跳帧；1 MiB 上限；写 FIFO 与双配额；握手 `soTimeout`；`ver=0` 明文；`detect()` 后立即关闭；`selectionId` 单调；目标租约与撤销同锁；连接槽含关闭中连接；IDC 建连单飞；入站 4 帧全局额度；目标校验；关键结果满队即关闭；提示单调 id 与界面确认。
- **完成标准**包括 S2 的 2 项、S4 的 IDC 相关用例、S15 队列策略，以及 IDC 单通道的 S14 连接信息和 S16 关闭反馈。S4 首连失败进入 `FIRST_CONNECT_FAILED` 并等待手动重试。双通道用例留到切片 3，`RETRIES_EXHAUSTED` 留到切片 4b，沿产品入口确认提示 ID 的验收见 [R6 发布门禁](#r6-发布门禁)。
- **前置**：切片 1。
- **状态** [ ] 部分完成。S2 的 2 项、S4 的过期选台重试、S14 的 2 项、S15 的 3 项直接队列策略用例和 S16 的 2 项已通过。S1 回归、所属模块测试、ktlint/detekt、架构检查和 APK 组装已通过。回环单测覆盖 `connKey` 盖章、写 FIFO 与双配额、写出时校验许可、失步拆连、坏登录帧跳帧、探测后关闭、选台租约原子撤销、连接槽和旧结果丢弃，以及入站 4 帧全局额度。保留型入站观察者随消费切片引入。

### 切片 3：S7 按键 + IB

- **场景**：S7 按键、IB 连接、版本门限、长按、电源确认、震动；同时验证 S4 的双通道独立与 IB-only。
- **模块**包括 Protocol 的 IB 传输与 IDC 按键编码、DeviceLink 的 IB 通道和写入申请额度、AppControl 与 Remote 的按键接线和路由、Host 的按键面板与震动，以及 Acceptance 的双通道夹具。
- **隐藏知识**包括 IB 下行忽略 checksum、有符号 `sid`、版本解析和 3.13 门限。握手顺序为 HELLO→MODULEINFO→CHANGETYPE，保活首次 10 秒，之后每 15 秒。批次有白名单和上限，部分写出即关闭。普通按键的 down/up 分开发送，电源确认使用同一批次。DeviceLink 的在途写入申请额度为 8，Host 的震动绕过系统触摸反馈开关。
- **完成标准**：S7 的 5 个测试通过；S4 的双通道独立与 IB-only 测试通过；S14/S16 的双通道用例通过。
- **状态** [ ] 部分完成。S7 的 5 项、S4 的双通道独立、IB-only 与首连失败通过，S1/S2/S14/S15/S16 已有用例回归通过。所属模块测试、ktlint/detekt、架构检查和 APK 组装通过。回环单测覆盖 IB 握手默认模式 `[32]`、带符号 sid、批次约束、部分写出与零帧撤销、队列上限、首连和手动重试、旧选台校验、写入额度、掉线、IDC click 的 `connKey` 盖章和双通道关闭。版本按分量解析（`3.29`→329，`3.2`→302），长按截止锚定按下时刻。验收在握手前配置 IB 版本，并给回环 I/O 线程留出有界的记录时间。按实际写出结算推进输入状态留到切片 5。
- **前置**：切片 2。

### 切片 4a：S3 历史

- **场景**：S3 历史与冷启动。
- **模块**包括 History 的 `schema=2` 存储、AppControl 的启动恢复与记录交付、Host 的历史卡和 AtomicFile。IDC 元数据随 DeviceLink 的选台结果交付给 History。
- **隐藏知识**：一次性启动恢复资格；唯一记录；IDC 元数据补写沿用同一选台标识；忘记历史后丢弃旧补写；`Properties` 的 ISO-8859-1 与 8192 上限；原子写与回读；关闭尾写；升级/首次保存/回退三个阶段。
- **完成标准**：S3 的全部测试通过；同名文件覆盖行为已验收（旧读取器对 `schema=2` 返回不支持）。
- **前置**：切片 3。
- **状态** [x] 完成。S3 的 13 项、S1/S2/S4/S7/S14/S15/S16 回归及 S6 的启动前失效用例通过。验收覆盖升级忽略旧数据、首次保存覆盖同名文件、回退时旧读取器拒绝 `schema=2`，以及忘记设备后空记录阻止回退导入旧偏好。回环覆盖 IB 首存、同选台 IDC 补写及忘记后拒收补写。单测覆盖字段与文件大小边界、写入超时、原子文件中断恢复和清空回读。共同 5 秒截止与历史尾写通过产品入口验证。受影响模块的单测、ktlint/detekt、架构检查和 APK 组装通过。全量验收 77 项中有 35 项后续切片的既有失败，与改动前基线逐项一致。

### 切片 4b：S5 掉线与重连

- **场景**：S5。
- **模块**由 Protocol 补齐 IDC 心跳、ACK 与 ping，使用切片 2 已有的管理写额度。DeviceLink 消费通道掉线结果，为 IDC 与 IB 提供统一的重试策略。AppControl 发布重试状态。
- **隐藏知识**以 [S5](../spec.md#s5p0掉线与重连) 为准。等待期手动重试沿用当前轮次，不可用时手动重试开启新预算，关闭中的连接仍占槽。断开或换台撤销重试。
- **完成标准**包括 S5 全部用例、S4 首连失败的回归和 IDC 心跳、掉线与 ping 的回环检查。用可控事件和虚拟时钟保留重试触发前与到点的精确断言，真实 I/O 等待明确的握手、断线或关闭结果。
- **探活回归**保留 `IdcProbeTest` 和 `IdcConnectionPingTest` 的约束，覆盖健康与静默对端、管理写额度、从写出开始计应答时限，以及旧 ACK 无法完成新探测。
- **前置**：切片 3。
- **状态** [x] 完成。S5 的 10 项、S1/S2/S3/S4/S7/S14/S15/S16 回归及 S6「启动前失效」共 49 项定向验收通过。S4 首连失败保留手动重试，两通道验证 `RETRIES_EXHAUSTED` 及 S15 错误提示。回环和虚拟时钟验证重试边界、手动预算、撤销后拨号许可、关闭占槽与截止冻结。IDC 心跳、掉线、探活回归与分段握手总时限由 Protocol 单测覆盖。受影响模块的单测（Protocol 76、DeviceLink 79、AppControl 33、Android 5）、ktlint/detekt、架构检查和 APK 组装通过。

### 切片 4c：S6 Wi-Fi 变化

- **场景**：S6。
- **模块**由 Host 经 `PlatformServices` 提供网络身份观测。DeviceLink 装配生产发现，接管有效 Wi-Fi 身份和失效通知。AppControl 根据 DeviceSelection 的选台状态执行断开、提示与重扫。
- **迁移**将 `SocketDiscovery` 的构造和 `WifiIdentityTracker` 的使用收回 DeviceLink，移除 Host 中扫描回调所读的身份副本。平台提供系统网络标识和发现所需的地址、前缀。
- **完成标准**包括 S6 全部用例。同网络重复观测保留当前扫描。即使地址、前缀相同且 SSID 缺失，换网也会清除候选并作废旧扫描。旧网络的迟到通知由所有者丢弃。启动前失效只处理一次，历史保留，设备页等待用户重新选台。
- **前置**：切片 4a（历史）与 4b（连接状态）。
- **状态** [x] 完成。S6 的 8 项（丢失与同地址换网的断开、提示与重扫，丢失后新网络可用时刷新重扫，同网络重复观测保留扫描与连接，扫描中换网清除候选，旧网络迟到观测丢弃，启动前失效）全部通过；S1/S2/S3/S4/S5/S7/S14/S15/S16 已实现场景回归通过（定向验收 56 项）。复盘 #1 修正已落实：DeviceLink（`Discovery`）是唯一 Wi-Fi 身份所有者并在无可控发现输入时装配生产发现，`Lost → Available` 时在扫描仍运行时以新身份重启扫描，AppControl 只经单一观测入口收 route 失效并按 `DeviceSelection` 选台状态断开、提示与重扫；Host 统一 Wi-Fi 专用网络请求且只对曾观测为 Wi-Fi 的网络报告丢失，启动快照不只看默认网络；IB 按键与 `CHANGETYPE` 报文体由 Protocol 类型化工厂构造，`IbCommand` 原始构造收紧为 Protocol 内部；`Discovery.close` 接收共同截止的剩余时间，关闭中连接仍占槽的既有语义不变；冷启动加载的历史记录在元数据未变时重连不重写磁盘。`checkTargetArchitecture` 同时把守 Host 与 AppControl 不引用生产发现装配与 Wi-Fi tracker。受影响模块单测（Protocol 76、DeviceLink 92、AppControl 36、Android 8）、ktlint/detekt、架构检查和 APK 组装通过。

### 切片 5：S8 触控板、手柄、方向盘

- **场景**：S8。
- **模块**由 Protocol 编码 IB 输入报文体，DeviceLink 经 `DeviceSelection` 交付类型化写出结算。Remote 迁移现有按键和新的 `InputSession`，Host 提供三个面板。
- **隐藏知识**：四种模式映射到两种 IB 模式值（`DEFAULT=32`、`JOYSTICK=1`）；`desiredMode` 与已发布模式分离；`modeEpoch` 手势代际；40ms 节流从写入完成起算；按类合并与边沿封段；64 容量按段计；`QUEUE_FULL` 的采样/点击/松手差异；`hasNonNeutralAxes` 只反映最后成功写出的手柄帧；轴映射 0/1/2/5、中心 128、死区 0.10；先排空、再回中、再 `CHANGETYPE`。
- **完成标准**包括 S8 的 6 项与 S7 回归。覆盖按下零帧撤销、申请接纳后写入失败、松手早于按下结算，以及部分写出导致通道关闭。同一选台换会话后丢弃旧结算。已发按键、摇杆状态和节流以实际写出结算为依据。
- **状态** [x] 完成。S8 的 6 项、S7 的 5 项通过，S1/S2/S3/S4/S5/S6/S14/S15/S16 回归通过（定向验收 64 项；全量 88 项中 24 项为 S9–S13 后续切片的既有失败）。Remote 新增 `InputSession`（40ms 节流从写出完成起算、按类合并与边沿封段、64 容量按段计、`QUEUE_FULL` 对采样/点击/松手的差异处理、`hasNonNeutralAxes` 只反映最后成功写出的手柄帧），按键在按下结算写出后才计为已发送、松手早于结算时延迟补发抬起、零帧撤销不发抬起；模式切换串行排空、回中、`CHANGETYPE`，`desiredMode` 与已发布模式分离，`modeEpoch` 隔离旧手势与旧结算。DeviceLink 的 IB 写入句柄带会话标识，同一选台换会话后旧结算被丢弃且手柄意图在新会话上重应用。Protocol 的 `IbCodec` 新增鼠标移动与手柄轴（0/1/2/5、中心 128、死区 0.10）类型化工厂。Host 提供触控板（无 IB 禁用鼠标区并提示、方向键保留）、Xbox 手柄与方向盘面板及模式切换入口。受影响模块单测（Protocol、DeviceLink、AppControl、Android）、5 模块 ktlint/detekt、`checkTargetArchitecture` 与 APK 组装通过。
- **前置**：切片 3。

### 切片 6：S9 文本指令 + S13 系统属性

- **场景**：S9、S13。
- **模块**包括经 `DeviceSelection` 使用 IDC 的 TextCommand 和 SystemProperties，以及 Host 的文本指令弹窗与设置页属性卡。
- **隐藏知识**：ASR 模块全名 `com.yunos.tv.asr:etao`；完整会话帧与 150ms；`finish="true"`、`result_code=0`；转义后 64 KiB 上限；超时补发 `record_stop`；SysProp 键校验；单飞 5 秒；`cmdReqID` 与会话匹配。
- **完成标准**：S9、S13 的全部测试通过。只需 IDC 的用例显式使用 `ib = false`；需要双通道的用例注明前置切片 3。
- **状态** [x] 完成。S9 的 4 项、S13 的 3 项通过，S1–S8/S14/S15/S16 回归通过（定向验收 69 项；全量 88 项中 18 项为 S10–S12 后续切片的既有失败）。Protocol 补齐 ModuleAvailability、VConn 与 SysProp 请求/应答编解码，Transport 新增多帧 FIFO 任务；DeviceLink 引入 IDC 会话标识、模块实例注册（重复广播复用同实例、替换先离线后上线、`VConnFin` 与离线移除、目录 64 与元数据 2048 上限故障会话）和入站观察者分发（回合内同步投递、4 帧全局额度处理或丢弃后归还、耗尽故障会话），模块首写在同一 FIFO 任务内先 SYN 再 DATA 且 SYN 只写一次（被撤销而未写出时不消费 SYN 声明）。TextCommand 落地完整会话（150ms 间隔、`finish="true"`、`result_code=0`、转义后 64 KiB 上限、单飞、未写出 `record_stop` 时（含末帧自身超时）有界补发一次 `record_stop`、下行 payload 立即丢弃），SystemProperties 落地键校验（空白/字符/UTF-8/NUL）、单飞 5 秒与跨会话单调 `cmdReqID`（按选台＋会话＋ID 匹配应答、不信回显键，结果发布到快照）。Host 提供文本指令弹窗与设置页属性卡（空值 `(空)`、未确认提示）。验收回环电视补模块广播、VConn 记录与属性应答，S9 首帧与 S13 成功两处改为确定性等待真实 I/O 结果。受影响模块单测、5 模块 ktlint/detekt、`checkTargetArchitecture` 与 APK 组装通过。
- **前置**：切片 2。

### 切片 7：S11 截屏

- **场景**：S11。
- **模块**包括经 `DeviceSelection` 使用 IDC 的 Screenshot，以及 Host 的截屏页、图片保存和 Android 6–9 写权限。
- **隐藏知识**：`rcsVersion >= 2100200800` 版本门；会话内请求 ID 不复用；连拍预留；应答可先于 Written；8 MiB 图片预算；最多 2 个读取和 2 组在途截取；保存固定 `ImageRef`；关闭时余额报告；MediaStore `Pictures/TVLink`。
- **完成标准**：S11 的 4 个测试通过。只需 IDC 的用例显式使用 `ib = false`；需要双通道的用例注明前置切片 3。
- **状态** [x] 完成。S11 的 6 项（原 4 项加固定预览帧保存与取消连拍）通过，S1–S9/S13–S16 回归通过（复盘 #2 修正后定向验收 77 项，单测 Protocol 100、DeviceLink 102、AppControl 122、Android 8；S10/S12 为切片 8/9 的既有失败）。Protocol 补齐截屏请求/应答编解码（20900/21000、1280×720 q90 参数、`dummy` 段加 LPBytes JPEG），登录版本 0 报告为无版本、正值沿握手进入 `DeviceSelection.State.rcsVersion` 并在掉线时清除；近 1 MiB 的合法 JPEG 帧可完整通过既有帧读取上限。Screenshot 自持版本门常量并落地版本门（低于门限不发请求、未知提示「能力未知，可尝试」并允许尝试）、会话内请求 ID 预留、连拍 5 帧按写出结算后间隔 300ms、单回合原子登记与写出（应答可先于 Written 到达，写失败清理帧）、最多 2 组未结束截取（含仍在解码的退休组）、按到达序推进最新帧、8 MiB 图片预算先淘汰再预留（仅计待解码原图 + 驻留缓存，读者 `copyOf()` 副本由最多 2 个全局并发读租约 × 1 MiB 帧上限独立封顶）、换台/断线保留已收截图队列供离线保存；预览解码完成前保持旧画面不闪白，保存严格绑定已呈现帧的 `imageId`（Android 6–9 权限弹窗期间持租约防淘汰），保存 5 秒未确认只结束等待；关闭截止点冻结未结清截取、保存与租约并汇入 `CloseReport`（所有者 `Screenshot`）。截屏应答在回合内复制 JPEG 后归还入站帧额度。`Contract.kt` 的 `ScreenshotImageLease` 为纯 Kotlin 接口，异步单回合释放不重入。Host 在 `ConnectedScreen` 补齐主 Tab 与「更多」子页导航（含截屏页入口），预览解码在 IO 持租约完成，保存经 MediaStore 写 `Pictures/TVLink`，Android 6–9 先请求写权限、拒绝不保存，清单已补 `WRITE_EXTERNAL_STORAGE maxSdkVersion=28`。验收回环电视以真实 IDC 帧应答排队的 JPEG 并以登录版本 0 表示未知版本，S11 连拍与取消等待改为不推进虚拟时钟的确定性等待。受影响模块单测、5 模块 ktlint/detekt、架构检查和 APK 组装通过。
- **复盘 #2（切片 5+6+7）落地**：架构保持五模块与单回合不变，已按复盘 #2 落实 **C1**（`IdcModuleRef` 结构化 `ModuleKey`、FIFO 执行时首写 SYN 结算、`IdcTransport.WriteResult` 三态、删除 `PendingIdcWrite` 转发层、ASR 仅在 stop 确定未写时补发、通用命令拒绝 VConn 报文）、**C3**（`writeIb` 校验 `selectionId + ibSessionId`、防早松手跨会话迟到 UP、`sessionHasNonNeutralAxes` 归 Remote 会话、`modeEpoch` 贯穿 Remote→快照→Host、手柄十字键不回退 IDC、0.10 死区归 Remote）、**C2**（上述截屏统一资源账、预览提交契约与 Host 完整导航），以及 S13 设置卡行内错误提示与 S9/S11 确定性等待收紧（提交 `c0c8f48`、`9938d32`）。
- **前置**：切片 2。

### 切片 8：S10 投屏

- **场景**：S10。
- **模块**包括从 DeviceLink 获取当前选台有效路由的 Cast，以及 Host 的投屏页、选媒、SAF 和缓存。
- **隐藏知识**：ddh 端口优先、13520/13521 兜底；`/rate` 整数；不推 `/event` 时轮询、完成即停；严格 `Content-Length`、短正文/超长正文处理；先武装再写；10 秒判死；`setmedia` 四类结果；HTTP 注册表、Range/416、来源 IP、HEAD/404/405/query、写超时；读者租约；2 份内容容量与 `uncertain`；双控制会话；MIME 优先级；缓存清理。
- **完成标准**：S10 的测试通过；另加两项验收：写超时（客户端打开响应后停止读取，服务器在超时后关闭连接并归还读取额度）；IPv6 选台后电视能回拉媒体（URL 使用对应地址族，来源按规范化地址校验）。只需 IDC 的用例显式使用 `ib = false`；需要双通道的用例注明前置切片 3。
- **前置**为切片 2 的 IDC 连接；开工先落实复盘 #2 **C5**（Protocol 从已接纳 Socket 提供实际本地/对端端点，DeviceLink 交付带选台、IDC 会话身份与地址族的有效路由，Cast 的 IPv4/IPv6 验收直接选对应回环地址并仅注入端口）。
- **状态** [x] 完成。S10 的 11 项（既有 9 项加写超时、IPv6 选台回拉两项新增验收）全部通过；S1–S11、S13–S16 共 78 项全过；全量验收 94 项中 89 项通过，5 项失败全为切片 9 的 S12 既有失败。受影响模块单测 Protocol 103、DeviceLink 103、AppControl 149、Android 8 全部通过，5 模块 ktlint/detekt、`checkTargetArchitecture` 与 APK 组装通过。**C5 落地**：Protocol 新增 `IpAddresses`（IPv4/IPv6 规范化文本，`::1` 与展开写法等价）与 `IdcTransport.sessionEndpoints()`（已接纳 Socket 的实际本地/对端地址与地址族）；DeviceLink 新增 `EffectiveRoute`（选台、IDC 会话、目标 IP、实际本地/对端地址、地址族、ddh 投屏端口），仅在当前已接纳 IDC 会话存活时交付，交付后随换台、断开与 Wi-Fi 失效立即失效；`ConnectionPorts` 新增 `castPort`/`castPortFor` 仅覆盖投屏控制端口，回环验收直接选 `127.0.0.1`/`::1` 不重写地址。Cast 端口策略为覆盖端口优先、ddh `projectionPort` 次之、缺省依次 `13520` → `13521`。同选台内 IDC 会话掉线重连不拆 Cast 会话：路由交付仅门控新投屏，控制操作按「重建一次」自愈，换台/断开/换网才整体退休。Cast 实现私有 HTTP/1.1 控制通道（先武装等待队列再写、`Content-Length` 严格解析含短正文判死与超长截断 64 KiB、10 秒无响应判死、`/setmedia` 四类结果且 `UNCERTAIN` 占槽不重放、替换媒体先断旧通道、`stop` 独立于普通控制门并在退休媒体后发出、`/event` 回 200、每秒轮询且 `completed`/停止/断开即停、乐观 seek 2.5 秒 ±3 秒确认窗口后回退实际进度）与内嵌 HTTP 供片（绑定路由地址族、从 8192 起试 100 端口、`type-<UUID>` 路径、仅已连接电视的规范化源 IP、GET/HEAD/405/404/query、单区间 206/416、系统 MIME 优先及扩展名推断、逐写超时关连接归还读者租约与 8 读者信号量）。选媒与缓存以纯 Kotlin `MediaInput`/`MediaSource`/`CastCache` 契约表达（主媒体 1 GiB、封面 16 MiB、启动清 `cacheDir/cast/`、最多 2 份未释放内容、`uncertain` 占槽、读者租约引用计数、删除失败只提示一次且不禁用本次会话选媒、下次启动重试）；准备进度含已复制/总字节并可取消。Host 新增投屏面板（SAF 选图/视频/音频含音频封面提取、进度与取消、播放/暂停/停止、拖动进度、倍速 1/2/3、音量 0..30、媒体地址）与设置/关于页投屏服务信息（服务器/协议版本、显示名、能力，源自 `GET /server-info` 同步进 `CastView.serverInfo`）。IPv6 异源拒绝的 socket 级证据受单回环主机限制（无法发出第二个 IPv6 源），由 IPv4 验收的真实 403 与 `MediaHttpServerTest` 的源地址谓词单测覆盖，IPv6 验收证明地址族 URL 与电视回拉的规范化来源校验。审查后修正：控制通道写权限按「当前活跃通道」判定（`stop` 在代际递增后仍真正写出且同通道可继续投屏）、换台拆除清空乐观 seek 目标与音量、全部控制建连经 `connectMutex` 单飞、媒体条目在自身锁内原子完成密封校验/socket 登记/读者租约、缓存 `begin()` 失败仍关闭选媒输入、控制行 8 KiB 上限、缓存清理失败如实返回与提交失败删除临时文件、轮询按通道记录以在 heal 后立即重启。

### 切片 9：S12 应用管理

- **场景**：S12。
- **模块**包括经 `DeviceSelection` 使用 IDC 的 Apps，以及 Host 的应用管理页。
- **隐藏知识**：RPM 唤醒→系统信息→分页；requestId 跨页保持；整页拒绝语义；安装结果 2=下载开始；安装状态推送无事件 ID；8 个副作用槽；30 秒卸载令牌。
- **完成标准**：S12 的 6 个测试通过。只需 IDC 的用例显式使用 `ib = false`；需要双通道的用例注明前置切片 3。
- **前置**：切片 2；开工先落实复盘 #2 **C6**（DeviceLink 提供带会话身份的 IDC 订阅过滤及「接纳会话 → 初始目录 → 上下线」有序回合交付，AppControl 完成一次选台交付与领域更新后合并发布一致快照）。
- **状态** [x] 完成。S12 的 8 项（既有 6 项加切换电视后旧卸载令牌失效、安装状态推送按包名合并与旧页丢弃）全部通过，全量验收 96 项 0 失败（S1–S11、S13–S16 回归），只需 IDC 的用例已显式 `ib = false`。受影响模块单测 Protocol 105、DeviceLink 106、AppControl 167、Android 8 全部通过，5 模块 ktlint/detekt、`checkTargetArchitecture` 与 APK 组装通过。**C6 落地**：DeviceLink 新增 `SessionAccepted` 事件与 `IdcInboundFilter`（按 `ModuleKey` 或命令 `packetId` 过滤）及 `observeIdcInboundFiltered`；登录后、接纳发布前的模块广播只更新会话目录，接纳回合内在选台发布后按「接纳会话 → 初始目录 → 后续上下线与载荷」交付，迟订阅在自身回合内回放同一顺序，入站载荷仍在回合内同步处理后归还全局 4 帧额度。AppControl 的 `mergedSelectionSnapshot` 在批处理深度下完成全部领域所有者更新后只发布一次一致快照，导航到应用页的激活也并入同一次发布。Protocol 补齐 `Cmd_LaunchSth(20400)` 单 LPString 编解码；RPM 帧格式与分页编解码归 Apps（`RpmCodec.kt`）。Apps 落地唤醒→等模块（10 秒超时转 `UNSUPPORTED` 并提示「电视不支持应用管理」）→`SYSTEM_REQUEST(40)`/`SYSTEM_RESPONSE(41)` 就绪门→自动 `LIST_REQUEST(4)` 分页（`requestId` 跨页不变、整页拒绝、合并上限 1024、缺名回退包名并按显示名排序、10 秒 deadline）、最多 8 个副作用槽（取消只停本地等待并撤销 writer，槽位等真实写结算释放）、30 秒一次性卸载令牌（实时倒计时、确认先关弹窗再校验模块实例与截止）、安装对话框行内错误保持打开且 `result=2` 只报 `DOWNLOAD_STARTED`、`APP_STATUS(9)` 按包名合并最新一条且不因内容相同去重，关闭时未结清写汇入 `CloseReport`（所有者 `Apps`，共同 5 秒截止冻结）。Host 新增应用管理页（就绪原因、列表、刷新/打开/卸载/安装、卸载确认来源设备与倒计时、安装行内错误、在途与最近操作及取消）。验收回环电视实现真实 `Cmd_LaunchSth(20400)` 与 appstore 模块 VConn 应答（40→41、4→分页 5、14→15、11→12、7→8 且 `result=2`、9 推送）。

### 切片 10：发布条件收口

- **场景**覆盖 S14 设置和关于、S15 提示、S16 返回与关闭，并从 Android Launcher 验收全量用户路径。
- **模块**涉及全部目标模块，迁移顺序见 [R6 发布门禁](#r6-发布门禁)。
- **隐藏知识**：提示队列容量 3 与错误优先；返回键白名单；异步关闭与 5 秒共同截止；历史尾写失败保持立即退出，由宿主在进程仍运行时尽力提示，接受“提示可能不可见”的边界。
- **完成标准**见 [R6 发布门禁](#r6-发布门禁)。
- **状态** [ ] 部分完成（门禁 #1–#3 已完成、#4 待真机）。R6-B 已落地：五模块单 Android target KMP（KMP 模块单测 `:module:testAndroidHostTest`、宿主 `:androidApp:testDebugUnitTest`，均接入根 `check`），删除 14 个旧 Gradle 项目/桌面/CMP/旧脚本，迁移三套架构与契约检查；全量离线 `check :androidApp:assembleDebug` 通过（本地单测 Protocol 68、DeviceLink 80、AppControl 201、Android 21、Acceptance 104，共 474 项，0 失败），真机冒烟（门禁 #4）待用户执行，见 [R6 发布门禁](#r6-发布门禁)。
- **前置**：切片 1–9。

## 验收契约修订

切片 1

- 切片 1 将产品契约迁入 `:application`，由 `createApp` 接收 `PlatformServices`。`commonMain` 与 Android 验收任务迁移随 R6 一起完成。[ADR 0006](../adr/0006-acceptance-test-isolation.md)
- 首片平台接口包括时钟、可控发现输入和网络事件。
- 设备卡片用 `connect(candidate)`，手动 IP 用 `connect(ip)`。所有者执行前核对候选标识。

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

- **R6-B 已确认**：独立 `:acceptance` 使用 `com.android.kotlin.multiplatform.library` + `withHostTest {}`，实际单测任务为 `:acceptance:testAndroidHostTest`；旧 JVM 入口 `:acceptance:test` 已随模块转换移除。
- **C4（R6 `commonMain` 迁移前）**：确认 `Contract.kt` 公共签名引用的 `:connection` 边界类型（`DiscoveryInput`、`WifiObservation`、`ConnectionPorts`、`MonotonicClock`、`CloseReport`、`Channel` 等）归属与依赖图对齐，保证迁入 `commonMain` 后公共契约只引用可移植边界类型（`ScreenshotImageLease` 中的 `AtomicBoolean` 已在复盘 #2 C2 迁出 `Contract.kt`；切片 8 的 `MediaSource`/`MediaInput` 须直接使用纯 Kotlin common 签名）。签收随 R6 发布门禁复核。**R6-B 落地**：`Contract.kt` 与 `NoticeQueue.kt` 已迁入 `:application` 的 `commonMain` 并通过编译（契约只引用纯 Kotlin 镜像边界类型，`MediaSource`/`MediaInput` 为 common 签名）；`api(:connection/:protocol)` 已收紧为 `implementation`，宿主与验收经编译 fixture 证明不可见两模块。
- **C5（切片 8 + 复盘 #3 波次 1 `3fa6420` 已落实）**：DeviceLink 交付已接纳 IDC 会话的有效路由（选台、会话、规范化与带 `%zone` scope 的本地/对端地址、地址族及有效投屏端口），Cast 严格分离拨号/绑定端点与规范化 URL/来源校验，同选台端点/scope/端口变化退休重建。
- **C6（切片 9 + 复盘 #3 波次 2 `30a7ad6` 已落实）**：DeviceLink 在同一控制回合内原子完成 IDC 过滤订阅注册、快照读取与「接纳会话 → 初始目录 → 上下线」回放，`AppControl` 在回合末（含异常路径 `finally`）一次性公开一致快照，Apps/ASR/SysProp/Screenshot 对齐统一过滤订阅，`AppsService.onSystemResponse` 合并 `READY` 与首轮列表 `LOADING` 一次发布。
- **复盘 #3 R6 前修补已全部收口**（波次 1 `3fa6420` + 波次 2 `30a7ad6`，本机 `--rerun` 全绿：Protocol 107 / Connection 108 / Application 206 / Android 15 / Acceptance 104，五模块 ktlint/detekt、`checkTargetArchitecture`、`:androidApp:assembleDebug` 通过）：
  - **C7（`3fa6420`）**：`MediaHttpServer` 单锁终态 `seal` 与 bind token 身份止停（`stopIfCurrent`）、全量已接连接跟踪与回合零阻塞 I/O；`FileCastCache.FileWriter.commit()` 失败清理 `.tmp` 与退休条目待真正删除成功才释放容量；`COMPLETED` 清理缓存；`cacheReady.await()` 纳入取消清理、`AndroidMediaPicker` 单调 `requestId` 与根部 SAF launcher、16 MiB 封面决策收归 Cast；普通控制写出区分 `NOT_SENT`/`ACCEPTED`/`REJECTED`/`UNCERTAIN` 绝不重放未确认 POST、活跃媒体替换先断旧控制通道；投屏进度单位已由 `ori.apk` jadx 确认为双端毫秒（见 `docs/spec.md` §7）。
  - **C2/C3/C8/C9（`30a7ad6`）**：`ScreenshotPreviewHandoff` 驱动 `latestId` 解码与跨 dispatcher 原子 Pin 交接防泄漏、2 组并行额度与设备页离线截屏保存入口；移除遥控 5 个连续动作 `modeEpoch = -1L` 旁路、摇杆手势锁定原始代次、切模式停重复、IB 超时与回中 `QUEUE_FULL` 准确结算；Apps 按包名投影安装状态、状态码 `22` 映射已卸载、收紧包名/IPv6 URL 校验、初始目录不撤销唤醒且 `SYSTEM` 失败可刷新恢复、卸载确认先核对 ID、动作携带呈现 `selectionId` 与单一“取消全部等待”按钮；设备页在双首连失败时显示两通道状态与单通道重试、手输 IP 停搜、IB-only 页内不可用说明（Cast 保留存活会话操控并仅禁选媒）。
- **随切片 10 / R6 合并收口**：**C4**（五模块 KMP 单 Android target 与公共契约收口，已完成）、**C1**（合并 Protocol/DeviceLink VConn 分类）、**C10**（根部统一 `SnackbarHost`、Activity 稳定所有者与 `onPause` 释放、Manifest 遗留权限清理）、**C11**（独立验收移除 `COMPAT`/`sessionEndpoint`/`NoticeQueue` 直接访问）、**C12**（三套架构/契约检查迁移与 14 个旧项目/桌面/CMP/脚本退出，已完成）。

## 架构检查方案

当前 `checkTargetArchitecture` 检查新源码的旧包 import、项目声明依赖和 Host 的声明依赖闭包。过渡 allowlist 随 R6 收紧为[目标依赖图](../architecture.md#依赖方向)。APK 变体的解析结果和调用方可见性由发布门禁分别验证。

### 检查变更

修改检查前单独确认。迁移期间保留现有断言及其失败条件。

- R6 按各调用方的目标编译上下文迁移 `checkDomainContracts`，外部调用方使用实际 Android Host 与独立验收模块的编译 classpath。保留读取视图、应用装配、私有状态隔离和领域反向依赖隔离的正反约束，反例需以预期诊断失败。见 [AGENTS.md](../../AGENTS.md) 与 [build.gradle.kts](../../build.gradle.kts)。
- 新增产品入口正例，验证可装配 `PlatformServices`、执行应用动作和读取快照。新增越界反例，验证 Host 直接构造 `SocketDiscovery`、Acceptance 直接构造 `NoticeQueue` 或外部调用方直接操作通道实现时编译失败。
- 保留 S15 容量、错误优先和去重断言，并让产品验收从 `TvLinkApp` 观察提示、按 ID 确认。直接访问队列的用例归 `:application`，验收夹具使用产品入口和回环端口覆盖。
- R6 更新 `checkArchitecture` 的依赖约束与 `checkTargetArchitecture` 的依赖白名单和源码扫描目录。将 `checkDomainContracts` 和确认后的 Android 验收任务接入全量 `check`，CI 运行全量 `check` 并移除桌面 job。

## R6 发布门禁

R6 对应切片 10。切片 1–9 通过各自门禁后，按以下顺序收口。

1. 将 `MainActivity` 改接 `TvLinkHost`。目标逻辑库迁为仅含 Android target 的 KMP 模块，平台源集承载 Socket 等平台实现。产品契约及其公共签名引用的类型须能在 `:application` 的 `commonMain` 编译。确认独立 Android 验收任务。[ADR 0005](../adr/0005-kmp-and-ui-stack.md) · [ADR 0006](../adr/0006-acceptance-test-isolation.md)（**已完成**：五模块单 Android target KMP，`MainActivity` 已改接 `TvLinkHost`，契约在 `commonMain` 编译通过，验收任务确认为 `:acceptance:testAndroidHostTest`。）
2. 回环夹具直接选回环目标，通过 `ConnectionPorts` 覆盖端口，移除 `sessionEndpoint` 的地址重写，并保留换台与地址族断言。删除旧 Host、旧 `AppStore` 和由其导出的旧领域接口、旧功能模块、桌面模块与桌面源集。移除 Compose Multiplatform 插件和依赖。同步删除失去入口的测试、构建配置和脚本，清理到期的 `COMPAT(R6 旧代码整体删除时)` 别名与适配入口。按[检查变更](#检查变更)迁移仍有效的约束。同步 README、AGENTS 与受影响的架构文档。（**已完成**：14 个旧项目/桌面/CMP/旧脚本已删除，`settings` 仅剩五模块，根构建不再声明 CMP 插件。）
3. 运行全量现有和新增验收、`.\gradlew.bat check :androidApp:assembleDebug` 与架构检查。运行 `.\gradlew.bat :androidApp:dependencies --configuration debugRuntimeClasspath` 核对旧模块已退出 APK 依赖图，同时核对 `settings.gradle.kts` 已移除旧模块、桌面源集已删除。（**已完成**：离线 `check :androidApp:assembleDebug` 通过，本地单测共 474 项（Protocol 68、DeviceLink 80、AppControl 201、Android 21、Acceptance 104）；`debugRuntimeClasspath` 仅含 `:application/:connection/:protocol`，零旧模块、零 `org.jetbrains.compose` 工件；Python 工具测试 10 项通过。）
4. 从 Launcher 启动，在真实 Wi-Fi 上验证组播发现、搜索、停止与点击，并在真实电视上验证连接、按键、截屏和投屏。

## 复盘时机（R5b）

R5b 已确认五个 Gradle 模块及单回合模型。切片 4a–9 按[目标架构](../architecture.md)接入现有模块，接口调整和验收迁移随上列切片及 R6 验证。
