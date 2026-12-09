# 应用回合、装配与协作

> 状态：本文以重设计前的旧实现为对象，领域规则与协议事实仍有效。主要对应关系：旧 AppStore/AppViewModel/AppView → 现行 AppControl/`TvLinkHostViewModel`/`AppSnapshot`；旧 features/* 领域模块 → `:application` 领域；旧 `:shared` UI → `:androidApp` 宿主；旧 `:coordination` → 并入 `:connection`/`:application`。现行契约入口见[架构总览](../architecture.md)。


AppStore 拥有导航、启动恢复资格、应用动作队列和共同关闭。Connection、History、Screenshot 及 Apps 各自持有权威业务状态，AppStore 协调它们并发布不可变的 `AppView`。 [架构索引](../architecture.md)

## 参与条件

现有参与者的动作、结果和上下文变化沿既有回合提交。扩大参与范围时，先指出一个具体调用者，以及拆成两步会出现的矛盾呈现或接纳错误。仅在以下任一条件成立时引入共同提交。

- 同一个消费者需要在一版快照里观察多个模块共同变化的事实，例如换台后新目标必须与截图和 Apps 的旧上下文结算一起呈现。
- 一个动作必须共同接纳或撤销应用持有的资格，例如打开 Apps 页和接纳该次访问的加载需求，或配网交接时确认并撤销原页面句柄。

若固定的目标、会话、操作或访问身份加最终许可就能保障正确性，由所属模块处理动作和结果。应用级页面资格与关闭报告可以作为这些模块的输入或交接结果。需要新增参与者时，同时列出涉及的契约、消费者、迁移方式和能复现该竞争的反馈。

## 当前产品切片

AppStore 接收 `choose(DeviceTarget)`、指定通道的 `retry`、`disconnect`、`forgetHistory`、`navigate(NavigationAction)` 和 `dispatch(ScreenshotAction / AppsAction)`。默认队列容量为 128。入队结果为 ACCEPTED、BUSY、CLOSED、INVALID_INPUT 或 NOT_STARTED。ACCEPTED 表示应用接收了输入，业务结果由所属模块给出。目标和 Apps 动作的字段校验由所属模块提供。

`AppView` 包含 `revision`、`screen`、`castVisit`、`dongleVisit`、`routeDisconnectSequence`、`SelectionSnapshot`、`ScreenshotView`、`HistoryView` 和 `AppsView`。`AppViewModel` 通过 `val appView: StateFlow<AppView>` 与带单调序号的 `val notice: StateFlow<AppNotice?>` 直接向页面暴露状态与提示（配合 `showNotice` / `dismissNotice` 防止重复文本吞并或旧延迟关闭抹除新提示）；需要同版一致的页面经 `collectAsState()` 消费。领域根据自己的权威状态及明确上下文判断请求与恢复，呈现快照供观察。图片读取通过 `acquireImage` 交接所属模块的有界句柄。

AppStore 创建唯一的 DeviceSelection。装配者通过 `idcAccess`、`ibAccess`、只读 `connectionChanges` 和 `permitsTarget` 交接所需能力。平台壳提供具体平台适配器。AppViewModel 安装消费者和收集器后显式调用 `start(stopServices, startDiscoveryAfterProvisioning)`。此前普通动作返回 NOT_STARTED。首次 start 交接具名收尾动作和配网后的扫描入口，并从独立启动入口安排一次历史读取。 [编译依赖与反馈](change-feedback.md)

Android 复用 Discovery 使用的 Wi-Fi 订阅，通过 `wifiRouteInvalidated()` 输入应用回合。开始前最多合并保留一项失效，开始后按现有有界 FIFO 交付。队列满沿关键结果的 `ResultQueueFull` 关闭策略。失效回合使后续启动历史提议失去恢复资格；若当前已有选台目标，同一回合通过 `ConnectionInput.Disconnect` 撤销整个 `TargetLease`（收回 `permitsTarget`）、清除 IDC/IB/Cast/Screenshot/Apps 目标相关会话并切回设备页，同时递增 `AppView.routeDisconnectSequence` 提示用户重新搜索。 [连接契约](connection.md#当前连接切片与迁移范围)

## 跨领域参与表

表中列出每次动作需要共同接纳或发布的事实。普通回合固定给 Screenshot 和 Apps 提供当前连接上下文，Apps 同时收到当前访问身份。

| 输入或事实 | 同回合接纳或发布 | 发布后的交接 |
|---|---|---|
| 手动选台、发现候选选台、有效历史恢复 | Connection 撤销旧目标资格并产生新选台身份。设备页提交新选台后进入主界面。Screenshot 结算旧请求并保留带来源的图片，Apps 按新上下文结算 | Connection 对已提交的目标并行尝试 IDC 和 IB |
| 主动断开 | 取消启动恢复资格。Connection 清除目标，导航回设备页，Screenshot 和 Apps 清理目标相关动作 | Connection 结算旧会话。独立扫描由自己的拥有者管理 |
| Wi-Fi 路由失效 | 取消尚未接纳的启动历史恢复资格；有选台时断开旧目标（撤销 `permitsTarget`）、结算 Screenshot 与 Apps 并切回设备页，递增 `routeDisconnectSequence` | Connection 结算旧通道；Cast 关闭旧控制和供片；宿主提示用户重新搜索 |
| IDC 或 IB 的上下文变化 | Connection 提交当前选台的通道事实。Screenshot、Apps 按实际 IDC 上下文更新 | 各分支发布连接观察，独立消费者用会话和模块许可接续 |
| 当前选台首次成功通道 | Connection 提供首次成功的 remember 事实，History 与选台快照同回合接纳 | History 按自身顺序持久化 |
| History 恢复提议 | History 核对并消费该提议，AppStore 复核启动恢复资格后才可选台 | 有效选台后的建连仍由 Connection 安排 |
| 导航 | AppStore 在提交时更新页面和访问身份。打开或离开 Apps 的访问变化在同一回合交给 Apps | Apps 安排相应工作。Cast 选媒按已提交的访问资格接纳或作废 |
| `FindProvisionedDevice(page)` | 校验当前配网页句柄，撤销该句柄并发布设备页 | 装配者提供的入口启动 Discovery。候选选台是另一个用户动作 |
| 关闭 | 独立入口封住应用接纳、撤销资格，控制回合随后提交结束状态 | AppStore 在共同截止上汇总各拥有者的实际结算 |

发现列表从 `Discovery.resolve` 取得固定候选描述，再由 AppViewModel 提交选台。扫描身份在解析时核对。缺少模块或通道暂时下线时，主界面通过各通道状态呈现能力变化。 [Connection](connection.md) · [Discovery](discovery.md)

## 一次回合的提交

1. AppStore 路由意图和所属模块产生的输入。参与者通过 `ControlAccess.requireTurn()` 检查执行上下文，由自己的 `handle` 接纳或撤销有界资源并派生视图。
2. AppStore 一次发布新 revision。Connection 的上下文取自其更新结果，History 的恢复提议交回原模块核对。业务 pending、请求匹配和执行步骤由所属模块持有。
3. 各参与者通过 `afterCommit` 安排该更新的工作。配网成功后的扫描也在导航发布后交接。网络、文件和原生资源按实际拥有者的寿命执行及结算。

`ControlAccess` 提供回合检查，领域测试可用同一局部驱动核对。发布前的错误保留最后完整快照。回合或执行接线出现意外错误时进入应用故障关闭，遗漏的交付由拥有者释放。实际写入还受绑定发送许可约束，物理死亡或关闭请求可先撤销资格。 [关闭与交付](lifecycle.md)

## 独立拥有者的交接

| 拥有者 | 来自应用或装配的上下文 | 在所属模块处理 |
|---|---|---|
| Remote 和 IME | 分支访问接口、已提交连接变化、前台和页面变化，遥控提示使用 `permitsTarget` | 模式、连续流、键边沿、IME 会话和发送。RcController 与传输 writer 复核固定身份，提示交付复核原选台许可 |
| Cast | 同一已提交快照中的选台身份和端点、`permitsTarget`、已提交的 `castVisit` | 选媒接纳、准备、供片、控制与观察。进入激活后按目标和媒体寿命结算 |
| Discovery | 手动扫描，或配网导航发布后的启动回调 | 扫描、归并候选和 `resolve`。扫描状态由应用装配观察 |
| Properties、ASR 和 Dongle 设置 | IdcAccess 与已提交连接变化 | 各自的请求、订阅、结果和关闭，执行时核对会话或模块身份 |
| Provisioning 与 Android 桥 | 本次配网页句柄，配网结果交回导航入口 | 扫描配件、订阅和分片写入、结果判定与原生释放 |

独立拥有者各自核对来源，页面从所属拥有者读取观察。AppViewModel 恢复前台时通知 RcController，并把捕获的选台上下文交给 Cast，检查该次选台是否需要补建控制通道。增加同一 revision 的呈现承诺时，按参与条件重新审查。Android 选媒回调身份与重建后的交接属于平台媒体契约。 [Cast 目标交接](cast.md#目标页面与控制连接) · [平台媒体](media-access.md)

## 共同关闭

`requestClose()` 封住入口，撤销选台、配网页和领域资源资格，使用一个共同截止。四个参与领域在控制回合终结后收尾，装配交接的独立服务各自负责停止。桌面宿主等待报告，Android 在 ViewModel 最终清理时发起关闭。 [生命周期契约](lifecycle.md)

## 契约取舍与反馈

当前产品采用上述跨领域参与表，不再引入全域统一 `UserAction` 或应用级 `beginInput`。独立拥有者各自通过动作入口、只读观察与固定来源能力推进业务，实际入口的契约以正常调用和回归为准。

- **发现选台**：`AppViewModel.connectTo` 在点击时调用 `Discovery.resolve` 核对当前扫描身份并取得固定目标描述，再提交 `AppStore.choose`。重扫会使尚未解析的候选失效，已提交动作按捕获的目标和应用接纳资格处理。 [发现契约](discovery.md)
- **配网完成交接**：`Provisioning` 判定配网成功，页面携访问句柄 `ProvisioningPage` 提交 `FindProvisionedDevice(page)`。`AppStore` 校验并撤销旧页面句柄，发布设备页后调用装配的扫描入口启动 `Discovery`。 [配网契约](provisioning.md)

用 `:application:testAndroidHostTest` 核对换台一致快照、Apps 导航、配网发布顺序、队列压力与共同关闭。独立模块分别验证旧来源隔离和资源结算。真实路由变更时，按具体消费者和可复现行为判断是否需要共同撤销以及涉及的范围。 [模块反馈](change-feedback.md)
