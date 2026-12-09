# Connection 接口

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


当前产品经 DeviceSelection 处理目标及 IDC/IB 回合、首连与恢复、资源和最终发送资格。IDC 使用接口提供绑定到会话与具体模块实例的资格。
首连、恢复和手动重试政策由本文维护。

## 当前连接切片与迁移范围

现行 IDC 登录使用 `ver=0` 的明文协商，兼容范围取决于固件是否接受该版本。握手证据和原客户端加密组件的边界见[发现与 IDC](../re/01-device-discovery.md)。

IDC 和 IB 的传输由 protocol 提供。AppStore 装配 `DeviceSelection` 并注入同一 ControlAccess 和时钟。`handle` 处理目标、候选、死亡和重试输入，返回 `ConnectionUpdate(change, remember)`。AppStore 发布完整 AppView 后调用 `afterCommit`，由 Connection 发布只读连接观察并安排工作。物理回调先撤销确切资源，再报告输入。Connection 的 IDC 和 IB 分支分别负责各自的 Socket、首连和恢复，同次选台的两条通道独立推进。

真实接口位于`connection/IdcAccess`：`observeCommands(types, sink): AutoCloseable`、`writer(session): WriterAdmission`、`suspectUnresponsive(session)`。IdcWriter提供`writeCommand(packet)`、`writeModule(ref, payload)`及`revoke()`；Created/Unavailable/Busy明确区分。`observeModule(IdcModuleKey, sink)`报告具体模块实例。应用装配通过各类型访问接口及只读变化流提供能力。 [应用协作](application.md#当前产品切片)

会话上下文从 [ConnectionUpdate](#应用协作接口) 交给各领域。Screenshot 按自身协议门限推导能力。

CommandObservation包含确切session、真实packet及请求回显。接收者必须在接纳/丢弃后close；幂等关闭释放持有字节和交付额度，关闭后不可读。全部会话的命令与模块数据共享4份帧额度，单帧上限1MiB；旧会话未释放的帧继续占此总额度，原生连接另受两份未停止资源槽限制；压力溢出撤销该确切IDC。命令与模块订阅合计上限16，writer总上限32，取消/撤销后仍在写的writer不提前归还。连接子槽上限2，释放中继续占槽。

IdcConnection.send返回实际Written(completedAt单调毫秒)/NotWritten/Failed；仍只有一个稳态FIFO。普通写64额度，管理心跳另保留2额度，不越过已接纳稳态任务。调用者取得结算前不得修改packet。ping改为挂起函数，本地写与ACK各有3秒预算；ACK时间与具体探测关联，旧ACK不完成新检查。每会话只合并一份健康检查。

传输对象改为单次寿命，close后不可connect复活；重连创建新对象。终止与Socket/执行器/心跳/reader登记共用短同步门，资源关闭I/O在门外；实际关闭期间仍未停止。现有生产连接/发现调用方本来就逐次创建对象。send旧调用方可以忽略返回值，但忽略不代表电视确认；截图已消费实际结算。握手/保活例外仍按ADR 0001。该变化涉及protocol、Connection及所有IDC消费者，回环与shared回归必须一起运行。

DeviceSelection.beginClose永久封住后续Choose，再撤销已有目标；AppStore请求关闭时同步调用，防止已出队Choose越过关闭。关闭任务登记/投递与执行器shutdown共用lifecycleLock，Socket关闭仍由有界worker执行；不能只登记后在锁外投递，留下执行器已经停机的窗口。

接纳前保留事件，接纳后的输入在所属回合提交后交付。所有会话共用 4 份一次性数据帧额度，未关闭的 CommandObservation 和 ModuleObservation.Payload 继续占用额度。模块目录最多 64 项，每项名称和扩展元数据最多 2048 个 UTF-16 单元，待交付模块事件另有有限表。创建任务实际结束且 Socket、reader 和 writer 都停止后才归还连接子槽。槽满时保留当前一次待开始意图，等释放输入回到控制回合再决定启动。

破坏性迁移：删除直接select/disconnect/lastSelection业务入口，调用者改用ConnectionInput和handle/afterCommit；构造者必须提供真实ControlAccess与输入交付。测试用connection的test-fixtures驱动同一契约，不为产品保留第二个内部actor。历史存储已由History拥有，Connection首次接纳给出Remember事实，旧worker不再保存历史。线上协议未改变。

本轮破坏性范围：移除ConnectionMode.FULL/IB_ONLY及snapshot/binding.mode，Choose和AppStore.choose只接收目标。Discovery来源不限制首连；DevicePicker统一走choose，MainShell不再据扫描方式隐藏Cast。选中目标后进入主界面，各通道独立显示状态；Cast从目标本身建立独立连接，不以IDC/IB成败判定其可用性。历史记录原本已不保存模式，无文件转换；旧调用者删除mode实参并改读通道状态。

SelectionSnapshot.ibVersion是本次已接纳HELLO版本的规范化呈现字符串；断开为null，未知版本保留null而不从target.ibVer/ibSid发现提示补值。业务仍使用IbContext.version，不从view反推资格；Settings删除sid及重复的ibReady呈现。这个新增view字段无持久化迁移，消费者重编译并从AppView读取。

`SelectionSnapshot.idc/ib` 均为 `ChannelStatus(phase, initialResult, hasBeenReady, retryAt)`。阶段为 IDLE、CONNECTING、READY、WAITING_TO_RETRY、UNAVAILABLE 和 RETIRING。首次结果仅由 PENDING 结算为 SUCCEEDED 或 FAILED，后续手动成功不覆盖首次失败。`Retry(expectedSelectionId, channel)` 有来源核对，有限 `retryFeedback` 报告 STARTED、ALREADY_READY、BUSY 或 STALE。在等待期重试会提前执行原序号。Unavailable 下独立手动尝试失败即结束。手动成功后再掉线，自动恢复仍须取得本次选台的资格。截止从 Native 观测时刻起算，定时器仅报告输入。连接槽仍满时 RETIRING 只保留当前一次意图。

Android 路由失效时，应用经现有回合交付 `ConnectionInput.Disconnect`，直接撤销当前 `TargetLease`（同步收回 `permitsTarget`）、取消在途首连与重连定时器并清除通道会话，由用户重新搜索或重新选台建立新 `selectionId`。不再保留“仅暂停自动恢复而旧选台继续半活”的状态与 `isAutomaticRecoveryPaused`、`permitsTargetOnOriginalRoute`。

首版的 Kotlin 接口收口移除了 `binding`、`modules`、`packets` 和旧模块监听方法，原生 `connection` 仅供 Connection 内部的传输回归使用。装配者通过 `DeviceSelection.idcAccess`、`ibAccess` 和 `changes` 取得能力。外部消费者改用会话上下文判断可用性，通过 `observeModule` 和 `observeCommands` 接收带来源的观察。`shared` 与 `idc-business` 的测试按同一接口迁移。迁移范围为源码与测试，验证使用 Connection 回环、消费者回归和编译用例。 [运行反馈](change-feedback.md#运行反馈与成本)

## 应用协作接口

应用经 `DeviceSelection.handle(ConnectionInput)` 提交选择、断开和指定通道重试，从 `ConnectionUpdate.change` 取得 `SelectionSnapshot`、`IdcContext` 和 `IbContext`。发布应用快照后调用 `afterCommit`。定时器、候选接纳、物理死亡与恢复由 Connection 处理。 [应用协作](application.md#当前产品切片)

`IdcContext` 含 `SelectedTarget?`、`IdcSessionRef?` 和本次登录报告的 `rcsVersion: Int?`：`null` 表示未知，0 是已报告的值，只来自该 `session` 对应的已接纳握手，不从发现线索或旧连接继承。重连产生新的会话引用和版本事实；没有有效会话时 `session` 为 `null`，不代表 Cast 或 IB 必然不可用。相同的选台可以具有彼此独立的 IDC 与 IB 会话。Screenshot 等领域依据 `IdcContext` 推导自己的业务可用性，Connection 不维护“支持截图”等功能清单。

手输目标在应用入队前由 `isValidTarget` 校验。只接纳合法 IP 字面量，含 zone 的地址最多 128 UTF-8 字节，显示名称最多 256 字节。正式连接及目标资格由控制回合处理。

## 独立资源的目标许可

IDC 和 IB 通过绑定的 writer 取得最终写入许可。Connection 内部的 `TargetLease` 排序该许可与撤销。选台替换、断开（含路由失效引发的断开）和关闭同步撤销旧目标资格，独立拥有者复核时可立即观察到撤销。

Cast 从应用取得同一次选台的身份和端点，按原身份查询统一的 `permitsTarget`。与 Cast 的许可检查共享 `TargetLease` 的短同步点。Cast 在候选建连、控制写和供片读取的执行入口复核许可与本地资源。已经接纳的 I/O 由 Cast 结算。重选同一地址产生新身份和新许可。 [Cast 目标交接](cast.md#目标页面与控制连接)

首版采用上述 `TargetLease` / `permitsTarget` 统一守卫，不再保留独立 `TargetAccess` 接口或 `permitsTargetOnOriginalRoute`。

## 供Remote使用的IB接口

当前 `IbContext` 提供 `SelectedTarget`、`IbSessionRef` 和本次 HELLO 的可空 version。遥控据此计算点击与持续输入路由，模式和输入政策由 Remote 一侧持有。

```kotlin
interface IbAccess {
    fun writer(session: IbSessionRef): IbWriterAdmission
    fun reportInputLoss(session: IbSessionRef)
    fun observeCurrentApp(sink: (IbAppObservation) -> Unit): AutoCloseable
}

interface IbWriter {
    fun availability(): IbWriterAvailability
    suspend fun writeBatch(commands: List<IbCommand>, timeoutMillis: Long): IbWriteResult
    fun revoke()
}
```

writer 固定选台、IB 连接及独立句柄所代表的操作资格。创建结果为 Created、Unavailable 或 Busy，过期资格返回 Unavailable。writeBatch 提供本地写入结算，Connection 单独处理连接死亡。
Connection所有IB连接共享8份retained writer预算；创建writer先占一个完整批次额度，额度覆盖FIFO、等待容量、在途写入和取消后尚未结算的工作。
没有额度时同步返回Busy，不创建新的挂起任务或业务pending。每writer至多一个同时在途write，可在前次结算后顺序调用，因此全部未结算批次/容量等待者总数不超过该预算；FIFO另受writeQueueCapacity限制。
writer撤销后，直到其排队项、等待者、在途I/O和容量预留都结算才归还额度；不能在关闭尚未完成时先归还并无限建立新writer。
现行 `RcController` 在创建发送任务前取得 writer，InputSession 持有自己的固定 writer 额度。
`availability()` 反映调用瞬间的实时许可，区分原 IB 不可用和单个 writer 已撤销。InputSession 据此拒绝旧输入，并在排空截止到来时区分会话撤销和本地超时。传输仍逐帧获取最终许可。
batch是有界的稳态IB命令序列，不允许借此发送握手/保活；Remote用具体协议编码构造，UI不接触它。
writeBatch 将一个批次放进有界连接 FIFO，等待本地写入结算。队列满时立即结算零帧。连接 I/O 由后台 writer 执行。
每个writer同时至多一个write，InputSession也只允许一个在途批次；Connection不能把有界输入流搬入无界executor队列。
不同批次之间保持入队顺序；批次内相邻帧不被其他稳态批次插入，但每帧仍重新检查资格，撤销可截断批次。

| `IbWriteResult` | 本地事实与处置 |
|---|---|
| `Written` | 整批完成本地写入。电视的接收与执行仍待对端证据。 |
| `NotWritten` | 确定零帧。区分队列满、非法批次、writer 撤销、会话不可用和本批未许可即超时。 |
| `Unconfirmed` | 部分帧已写出，或本批已获许可但无法确定结果。Connection 同步撤销该确切 IB，安排后台关闭与死亡交付。 |

Connection 用本地单调时钟解释 `timeoutMillis`，逐帧在最终许可处检查本批截止。已完成的协议回执优先于迟到的超时处理。本批未获许可即超时，先撤销本 writer，再结算确定零帧，原 IB 保持可用。本批获许可后仍无法确定结果时，先撤销原 IB。上一批的许可与本批无关。调用方取消时也执行该批撤销规则，再向调用方传播取消。候补批次和取消后尚未停止的工作仍占额度。

Protocol 提供线格式、本地已完成前缀及零帧事实。Connection 将原连接死亡和单 writer 撤销区分后交付。物理故障先封住该连接的写入，再按各在途批次的实际情况返回零帧或结果未确认。已获许可的字节服从 [ADR 0001](../adr/0001-io-threading-model.md)。`revoke()` 只撤销该 writer 的许可。

Remote 无法在原 IB 完成必要收尾时调用 `reportInputLoss(ref)`。Connection 同步撤销仍有效且匹配的 ref，按已建立会话掉线政策处理。同选台的替换会话不受旧 ref 影响。当前应用观察仍按连接取最新值并附单调 sequence，订阅最多 16 个。

从 `:protocol:testAndroidHostTest :connection:testAndroidHostTest` 核对实际许可、队列、终止和结算，再由 `:application:testAndroidHostTest :androidApp:testDebugUnitTest` 核对输入语义。 [Remote 契约](remote.md)

## 供 IDC 领域使用的接口

构造领域模块时注入 `IdcAccess`，不能注入完整 Connection 或其可写状态。
它提供固定来源的订阅和绑定会话/操作的发送入口；不提供 `currentConnection()`。

```kotlin
interface IdcAccess {
    fun observeCommands(types: Set<Int>, sink: (CommandObservation) -> Unit): AutoCloseable
    fun observeModule(key: IdcModuleKey, sink: (ModuleObservation) -> Unit): AutoCloseable
    fun writer(session: IdcSessionRef): WriterAdmission
    fun suspectUnresponsive(session: IdcSessionRef)
}

interface IdcWriter {
    suspend fun writeCommand(packet: IdcPacket): IdcConnection.WriteResult
    suspend fun writeModule(module: ModuleRef, payload: ByteArray): IdcConnection.WriteResult
    fun revoke()
}
```

现行对应签名见 [DeviceSelection 写句柄](../../core/connection/src/androidMain/kotlin/app/tvlink/link/DeviceSelection.kt) 与 ChannelWriters，协议类型由 protocol 提供。
订阅的 `close()` 幂等。领域在开始选台前安装订阅，关闭期间撤销订阅。应用装配完成后开始接受动作。
模块按包类型或真实模块键订阅；`IdcModuleKey(name, category)`保留两个独立字段，原APK依据见RE05，不解析名称中的冒号。这是 IDC 多路复用的固定职责，不推广成任意应用 EventBus。
回调只转换成该领域的内部输入并尝试交付，不在 reader 上计算业务或等待 Store。

`CommandObservation` 保留 selectionId、connectionId、真实 packet 及原始请求回显。
`ModuleObservation` 为 Online/Offline/Payload，带 `ModuleRef`；引用包含选台、连接、模块编号及本地 moduleInstanceId。
订阅在首次选台前安装，不提供迟订阅重放。ModuleObservation.Payload只在未close时允许copyBytes；返回的副本归消费者自己的有限接纳预算，不能继续保留原传输帧。
同一来源保序，连接接纳前的输入先留在 Connection 的有界 outbox；接纳回合提交后才交给领域订阅者。
重复 online 保留实例；offline/Fin 先使旧模块资格失效。模块编号复用产生新实例。
线上无标记晚包的归属限制仍然存在，引用不制造不存在的 wire identity。

writer 创建结果为 Created/Unavailable/Busy；过期会话统一Unavailable。创建者负责最终 revoke。
writer永久绑定传入会话，并以返回的独立句柄表示本次操作资格；operationId留在业务领域，不复制进Connection。它只持有执行资格，不拥有请求超时、响应匹配、重试或业务进度。
取消操作时 revoke 必须在取消状态发布前完成；它与目标、通道、模块的最终发送许可共享短同步机制。

writeCommand/writeModule在afterCommit worker调用，进入该连接有界FIFO并等待本地写完，不等待电视业务应答。
结果为Written/NotWritten(Revoked)/Failed；不能把本地Written报告成电视执行成功。响应可能先于Written结果进入领域队列，消费者必须允许这一顺序。
writer 创建时占 Connection 的保留额度。每个 writer 最多一个在途 write，排队、等待容量、在途和关闭中都计入额度。额度耗尽时返回 Busy。
调用者取得Written前保留不可变packet/payload，发送侧复制或接管，不能在等待时修改。队列等待和写入有操作deadline，关闭/撤销结算所有等待。
取消等待后由Connection自己撤销该writer并可靠结算；已获许可的字节不能回收。真实I/O写失败/部分帧使该IDC失效，不能在已取消调用者里吞掉错误。
仍有同绑定业务操作时，领域不能为了局部超时直接关闭整个IDC；其writer撤销只终止该操作，其他操作独立。

`writeModule`在同一连接writer内确保该模块实例首次SYN先于payload，一次预留完整任务；每实际帧重新校验目标/连接/模块/操作资格。
模块唤醒、系统信息就绪、请求匹配归业务；SYN排序及实例复用归Connection。writeCommand拒绝VConnSyn/Data/Fin，模块数据必须走固定实例的writeModule。NotWritten指业务payload未写出，之前的SYN可能已成功；取消发生在SYN/data之间不会因此关闭健康的共享IDC。I/O失败仍使连接失效。
新接口替换sendCommand/sendModule的仅入队语义；旧业务迁移完成后删除旧旁路。
该规则适用于主动首次发送建立VConn的已知业务；需要无请求订阅或显式FIN的新业务须改此契约并提供协议依据。

## 会话疑似无响应

现行 `suspectUnresponsive(session)` 向 Connection 报告操作使用的具体会话。调用返回 Unit，过时或已有检查的报告被合并或忽略。Screenshot 和 Apps 先处理自身超时，再报告会话。
Connection 每会话至多启动一份健康检查。检查经保留的传输管理额度写心跳，本地写预算 3 秒，写完后再给新 ACK 3 秒。探测失败且该绑定仍有效时关闭其连接，由现行恢复政策处理。
旧ACK不能冒充这次探测成功，旧探测结果不能关闭新IDC。无探测额度/正在检查时不增加worker，正常周期心跳继续。
此有限快速探活政策替换“截图直接ping/关当前连接”，不修改首次失败不自动恢复的规则。工程超时值可调，不视为固件保证。

传输握手、IB 保活与稳态发送的线程区别保持 ADR 0001；不得据此声称所有写入经过稳态 FIFO。

## 模块内部：资源接纳

以下步骤不属于应用或其他领域必须学习的接口：

1. 登记尝试，在阻塞 connect 前把 Socket 放进可关闭槽。
2. 创建与撤销争用短同步点；槽已撤销时，新取得句柄立即交后台关闭，不能安装或继续连接。
3. 握手前装回调；连接级串行入口保留候选、死亡、模块和数据的来源顺序。
4. 成功保留 Candidate 并报告；创建者负责所有未接纳/落败资源。
5. `handle` 内核对选台/尝试，并同步 accept；核对资源存活、未撤销等，失败有明确结果。
6. accept 后可立刻死亡；Ready 只表示最近接纳事实，物理死亡先撤销发送资格，再可靠交付。
7. 早到快照可合并；一次性事件有界保序。拒绝连接时释放对应事件/资源。

同选台重连同样核对具体 attempt/connection/retry 身份。
Connection 不依赖 Screenshot、Apps、Cast 等类型，不知道哪些功能要在换台时清理。

## 能检验的接口承诺

Connection 自己的测试从选择/断开/重试和 IdcAccess 进入，用可控时钟、回环 IDC/IB 对端观察：

- 首连互不等待；任一成功只增加对应能力。
- 旧会话 writer 在目标替换后拒绝新许可；同目标旧回调不影响新尝试。
- 同目标接纳新会话时替换握手版本。版本未知时保持未知。发送由会话引用取得资格。
- 模块编号复用后旧 ModuleRef 不再可发送；首次 SYN/payload 保序。
- 入队压力有明确拒绝，已接纳失败能终结操作；关闭可中断自有阻塞操作。
- IB有界write、批次/逐帧许可、取消等待及完整性失效均可观察；旧writer不能使新IB失效。
- 持续Click与输入竞争时，全部writer/容量等待/在途/关闭中工作受统一预算；超额在产生新任务前拒绝，取消后额度不提前复用。

Apps/Screenshot 政策测试使用实现同一 IdcAccess 契约的可控适配器；适配器契约测试与回环测试核对发送许可和事件顺序。
业务模块维护者只需本页的应用/IDC 接口部分及所用协议材料，不必阅读候选接纳实现。

## 首连、恢复与手动重试

所有选台入口并行安排 IDC/IB 各一次首次尝试，各自超时。扫描提供信息/端点提示，不限制尝试。
任一接纳即开放对应能力，另一条只增加能力，不重建正常连接。
两次首次都失败报告 IDC/IB 首连失败，保留目标；不替独立 Cast 宣告失败。

首次失败不自动恢复。曾接纳通道掉线后：

| 通道 | 第一次恢复 | 失败后 |
|---|---|---|
| IDC | 掉线后5秒 | 再等15秒，最后尝试一次，失败停止 |
| IB | 掉线后1秒 | 每次失败后5秒继续，直到撤销 |

从掉线/前次失败观测时计算 deadline；计时早唤醒重新等待，不提前连接。
重新接纳后重置恢复周期；另一通道仍在首连不阻止恢复。
手动重试：Connecting 拒绝重复；Waiting 提前执行原计划并保留 ordinal；
Unavailable 开始一次独立手动尝试，失败不新建自动周期，成功恢复掉线恢复资格；Ready 不重建。
计时只报告 RetryDue；规则核对 retryId/phase 后发起连接。以上手动策略是本版工程选择。

`ChannelStatus` 分别记录 `initialResult`（`PENDING`/`SUCCEEDED`/`FAILED`）、`hasBeenReady` 与 `phase: ChannelPhase`（`IDLE`/`CONNECTING`/`READY`/`WAITING_TO_RETRY`/`UNAVAILABLE`/`RETIRING`）。
initialResult保留首次尝试历史；本次选台的手动成功不改写首次失败，hasBeenReady只在本次选台实际接纳后成立。
不建立globalConnected或FULL/IB_ONLY模式，能力根据当前连接事实独立推导。

## 模块目录与业务边界

模块目录是连接级事实。重复 online 保留实例。offline 和 Fin 先撤销旧实例的入口，再交付携带该实例来源的 `Offline` 观察。同编号真正重上线生成新 moduleInstanceId。
该身份只能隔离已标记的本地旧回调，不能辨认电视在同mid重上线后迟发的无标记payload。
业务请求匹配、分页、无ID单飞lane及超时由消费者拥有，不强加统一线上requestId。无关联推送仅作观察，不完成新请求；污染lane需新连接或有协议依据的重同步。
Connection不因某个业务超时直接断开共享IDC；使用suspectUnresponsive合并探活。掉线终结业务pending，不自动重放副作用。

## 资源默认值

工程初值：每通道最多2份未释放连接；全部未释放IDC共享32个writer、全部未释放IB共享8个writer；每writer最多1个同时在途write，可顺序复用；管理写保留2额度。
入站保留帧跨所有会话合计最多4份、每帧1MiB；Socket已经停止也不提前归还未close的观察帧。策略工作及各通道最多2份连接由Connection自己的有限资源表计量，连接子槽满时进入 `ChannelPhase.RETIRING` 态并等原槽真正结算后再决定尝试；不需要公共OwnerPool槽。
共同计量和交付规则见[生命周期](lifecycle.md)；关闭中、等待容量及已取消未结算工作仍占额度。

IdcAccess.writer已移除未使用的operationId参数。领域保留自己的操作身份；每次创建的writer本身是独立、可撤销且计量的许可。消费者同步删除该实参，现有FIFO、来源核对及结果语义不变；保留无实际约束作用的ID只会制造虚假承诺。

## IB实际传输与验证

protocol内IbChannel为单次寿命：阻塞connect前登记Socket，关闭与资源安装共用门，READY回调关闭不会再启动reader/keepalive。resourcesStopped核对创建、实际关闭、reader/keepalive、writer执行器与未结算批次。Connection负责资源寿命和恢复，RcController只通过IbAccess使用它。

writeBatch(List<IbCommand>, permission)返回本地Written(完成帧数、单调时刻)、NotWritten、Failed(已完成帧前缀、原因)。普通批次同一FIFO，最多8份排队/在途合计；每批1..32帧、总body最多65536字节、每项文本最多4096个UTF-16单元，仅接纳实际输入命令。管理帧不能混入FIFO，握手/保活线程例外仍按ADR 0001。每帧重查许可，写过前缀后失效关闭该IB；取消已取得许可的write由Connection保守使该确切IB失效。serverVersion缺失/无法解析为null；删除会把Unknown伪装成0的serverVer getter。原key/mouse/joystick等忽略结算的便利入口全部删除，消费者改用明确结算的writer。

真实回环覆盖FIFO/压力、帧间撤销、取消后未停writer、Socket预登记、READY关闭、版本未知、管理帧拒绝及有符号sid校验；ConnectionChannelsTest覆盖双通道独立接纳、首次失败/历史保留、手动重试、1s/5s和5s/15s恢复、旧ref隔离及两份旧IB未停时RETIRING。RcControllerTest覆盖压力时回中无法接纳、模式命令前旧样本/neutral顺序和后台不重放旧手势。它们不证明固件收到输入或原生设备行为，完整门禁及独立审查另见执行记录。

## 当前模块实例接口与消费者迁移

protocol的IdcVConn拥有单次模块寿命及同一FIFO内的首次SYN，Connection的IdcInbound集中接纳前outbox、固定来源实例、订阅交付和保留帧；IdcLane继续拥有连接/恢复及writer。没有增加通用总线或Socket基类。
ModuleRef包含IdcSessionRef、moduleId及本地instanceId；重复online保留ref，offline/Fin及实际编号复用撤销旧原生入口。按相同键同时在线的不同编号分别报告，不伪造全局模块唯一性。
破坏性范围为 `IdcAccess` / `IdcWriter` 新增必需方法、模块键以 `name` 与 `category` 两个独立字段表示，以及禁止用 `writeCommand` 绕过模块资格。消费者及可控适配器必须实现新订阅/发送契约；Screenshot 无模块行为，其适配器明确返回 `ModuleUnavailable`。无持久化格式变化。
Apps、ASR 和 Dongle 设置订阅具体模块实例。属性查询与 IME 订阅来源限定的命令。回环检查覆盖早到模块、重复上线、编号复用、SYN 顺序、旧排队发送及多接收者保留帧。
